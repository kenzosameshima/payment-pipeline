package com.example.messaging.outbox;

import com.example.messaging.MessagingTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * Forwards outbox events to the broker, oldest first, and marks each one published once the broker has
 * acknowledged it.
 *
 * Guarantees and trade-offs:
 * <ul>
 *   <li>At-least-once. If the process dies after the broker acknowledged an event but before the
 *       transaction marking it published commits, the event is sent again. Consumers deduplicate on the
 *       event id.</li>
 *   <li>Ordered. A failed send stops the batch, so a later event never overtakes an earlier one, and a
 *       transaction-scoped advisory lock lets only one relay run at a time across instances. The cost is
 *       that throughput does not scale with the number of instances.</li>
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
            transactions.execute(status -> publishBatch());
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

        List<OutboxRecord> batch = repository.findUnpublished(properties.batchSize());
        int published = 0;
        for (OutboxRecord record : batch) {
            try {
                publisher.publish(record);
            } catch (OutboxPublishException ex) {
                log.warn("Cannot publish outbox event {}; it stays in the outbox and will be retried: {}",
                        record.eventId(), ex.getMessage());
                metrics.publishFailed();
                break;
            }
            repository.markPublished(record.id(), MessagingTime.now());
            published++;
        }
        metrics.published(published);
        return published;
    }
}
