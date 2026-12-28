package com.example.messaging.consumer;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * What happens when processing a message fails.
 *
 * - A malformed message can never succeed, so it is dead-lettered at once.
 * - While the database is unavailable (see {@link DatabaseOutage}) the message is retried until it is back, however
 *   long that takes: the message is not at fault, and the ones behind it would fail the same way.
 * - Anything else is retried a limited number of times with exponential backoff. All retries block the
 *   partition, which keeps the messages of one key in order: a message is never applied before the ones
 *   that preceded it, and the next one waits for this one.
 * - When the retries run out, the original message is published to {@code <topic>.DLT} with the exception
 *   in headers, and the consumer moves on. If publishing to the dead-letter topic itself fails, the record
 *   is redelivered and handled again: nothing is dropped silently.
 */
public final class DeadLetterErrorHandling {

    public static final String DEAD_LETTER_SUFFIX = ".DLT";

    private static final Logger log = LoggerFactory.getLogger(DeadLetterErrorHandling.class);

    private DeadLetterErrorHandling() {
    }

    public static DefaultErrorHandler errorHandler(KafkaTemplate<String, String> kafka,
                                                   MessagingProperties.Retry retry,
                                                   ConsumerMetrics metrics) {
        DeadLetterPublishingRecoverer deadLetters = new DeadLetterPublishingRecoverer(kafka,
                // Partition -1 lets Kafka choose, so the dead-letter topic need not mirror the partition count.
                (record, ex) -> new TopicPartition(record.topic() + DEAD_LETTER_SUFFIX, -1));

        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(retry.maxRetries());
        backOff.setInitialInterval(retry.initialInterval().toMillis());
        backOff.setMultiplier(retry.multiplier());
        backOff.setMaxInterval(retry.maxInterval().toMillis());

        // Each wait is a poll of its own, so an endless schedule stays inside max.poll.interval.ms.
        ExponentialBackOff untilTheDatabaseIsBack = new ExponentialBackOff(retry.initialInterval().toMillis(), retry.multiplier());
        untilTheDatabaseIsBack.setMaxInterval(retry.maxInterval().toMillis());

        DefaultErrorHandler handler = new DefaultErrorHandler((record, ex) -> {
            deadLetters.accept(record, ex);
            metrics.deadLettered(record.topic());
            log.error("Dead-lettered {}-{}@{} after {}", record.topic(), record.partition(), record.offset(), ex.toString());
        }, backOff);
        // Null means the default schedule above.
        handler.setBackOffFunction((record, ex) -> DatabaseOutage.caused(ex) ? untilTheDatabaseIsBack : null);
        handler.addNotRetryableExceptions(MalformedMessageException.class);
        handler.setRetryListeners(new RetryListener() {
            @Override
            public void failedDelivery(ConsumerRecord<?, ?> record, Exception ex, int attempt) {
                metrics.attemptFailed(record.topic());
                log.warn("Attempt {} failed for {}-{}@{}: {}", attempt, record.topic(), record.partition(), record.offset(), ex.toString());
            }
        });
        return handler;
    }
}
