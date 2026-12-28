package com.example.messaging.outbox;

import com.example.messaging.MessagingTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Forwards outbox events to the broker, oldest first, and marks each one published once the broker has
 * acknowledged it. Events with different keys are sent together; one with the same key as an earlier one waits until the
 * broker has that one.
 *
 * Guarantees and trade-offs:
 * <ul>
 *   <li>At-least-once. If the process dies after the broker acknowledged an event but before the
 *       transaction marking it published commits, the event is sent again. Consumers deduplicate on the
 *       event id.</li>
 *   <li>Ordered by key. An event is sent only after the one before it with its key was acknowledged, and a failure stops
 *       the batch, so none overtakes another with its key. A transaction-scoped advisory lock lets only one relay run at a
 *       time across instances. The cost is that throughput does not scale with the number of instances.</li>
 *   <li>The batch runs in one database transaction, so the lock is held while the broker is called. The
 *       batch size and the producer's bounded timeouts cap how long that can last.</li>
 * </ul>
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    /** Arbitrary constant naming the relay's advisory lock ("outbox" in ASCII). */
    static final long LOCK_KEY = 0x6F7574626F78L;

    private final OutboxRepository repository;
    private final OutboxPublisher publisher;
    private final OutboxProperties properties;
    private final OutboxMetrics metrics;
    private final TransactionTemplate transactions;

    public OutboxRelay(OutboxRepository repository,
                       OutboxPublisher publisher,
                       OutboxProperties properties,
                       OutboxMetrics metrics,
                       TransactionTemplate transactions) {
        this.repository = repository;
        this.publisher = publisher;
        this.properties = properties;
        this.metrics = metrics;
        this.transactions = transactions;
    }

    @Scheduled(fixedDelayString = "${outbox.relay.poll-interval:500ms}")
    public void poll() {
        try {
            // A full batch means that there may be more, and those must not wait for the next poll.
            Integer published;
            do {
                published = transactions.execute(status -> publishBatch());
            } while (published != null && published == properties.batchSize());
        } catch (RuntimeException ex) {
            // Never let a failure end the schedule: the next run retries.
            log.error("Outbox relay run failed", ex);
        }
    }

    /** Runs inside the relay's transaction. Returns how many events were published. */
    int publishBatch() {
        if (!repository.tryAdvisoryLock(LOCK_KEY)) {
            return 0;
        }

        List<OutboxRecord> waiting = repository.findUnpublished(properties.batchSize());
        int published = 0;
        boolean failed = false;
        while (!waiting.isEmpty() && !failed) {
            Set<UUID> keys = new HashSet<>();
            List<OutboxRecord> firstOfTheirKey = new ArrayList<>();
            List<OutboxRecord> later = new ArrayList<>();
            waiting.forEach(record -> (keys.add(record.key()) ? firstOfTheirKey : later).add(record));

            List<Long> acknowledged = publishTogether(firstOfTheirKey);
            if (!acknowledged.isEmpty()) {
                repository.markPublished(acknowledged, MessagingTime.now());
            }
            published += acknowledged.size();
            failed = acknowledged.size() < firstOfTheirKey.size();
            waiting = later;
        }
        metrics.published(published);
        return published;
    }

    /** Returns the ids of those the broker has acknowledged, once there is an answer for each that was sent. */
    private List<Long> publishTogether(List<OutboxRecord> records) {
        Map<OutboxRecord, CompletableFuture<Void>> sent = new LinkedHashMap<>();
        for (OutboxRecord record : records) {
            CompletableFuture<Void> answer = publisher.publish(record);
            sent.put(record, answer);
            if (answer.isCompletedExceptionally()) {
                // Without a broker every send blocks for a while before it fails, so the others are not tried.
                break;
            }
        }

        List<Long> acknowledged = new ArrayList<>();
        sent.forEach((record, answer) -> {
            try {
                answer.join();
                acknowledged.add(record.id());
            } catch (CompletionException | CancellationException ex) {
                log.warn("Cannot publish outbox event {}; it stays in the outbox and will be retried: {}",
                        record.eventId(), ex.getMessage());
                metrics.publishFailed();
            }
        });
        return acknowledged;
    }
}
