package com.example.ledger.consumer;

import com.example.ledger.LedgerProperties;
import com.example.ledger.event.MalformedEventException;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

/**
 * What happens when processing an event fails.
 *
 * - A malformed message can never succeed, so it is dead-lettered at once.
 * - Anything else (a database blip, a deadlock) is retried with exponential backoff. The retries
 *   block the partition, which keeps the events of one payment in order: a settlement is never
 *   applied before the events that preceded it, and the next event waits for this one.
 * - When the retries run out, the original message is published to {@code <topic>.DLT} with the
 *   exception in headers, and the consumer moves on. If publishing to the dead-letter topic itself
 *   fails, the record is redelivered and handled again: nothing is dropped silently.
 */
@Configuration
class KafkaErrorHandling {

    private static final Logger log = LoggerFactory.getLogger(KafkaErrorHandling.class);

    static final String DEAD_LETTER_SUFFIX = ".DLT";

    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka,
                                          LedgerProperties properties,
                                          LedgerMetrics metrics) {
        DeadLetterPublishingRecoverer deadLetters = new DeadLetterPublishingRecoverer(kafka,
                // Partition -1 lets Kafka choose, so the dead-letter topic need not mirror the partition count.
                (record, ex) -> new TopicPartition(record.topic() + DEAD_LETTER_SUFFIX, -1));

        LedgerProperties.Retry retry = properties.retry();
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(retry.maxRetries());
        backOff.setInitialInterval(retry.initialInterval().toMillis());
        backOff.setMultiplier(retry.multiplier());
        backOff.setMaxInterval(retry.maxInterval().toMillis());

        DefaultErrorHandler handler = new DefaultErrorHandler((record, ex) -> {
            deadLetters.accept(record, ex);
            metrics.deadLettered();
            log.error("Dead-lettered {}-{}@{} after {}", record.topic(), record.partition(), record.offset(), ex.toString());
        }, backOff);
        handler.addNotRetryableExceptions(MalformedEventException.class);
        handler.setRetryListeners(new RetryListener() {
            @Override
            public void failedDelivery(org.apache.kafka.clients.consumer.ConsumerRecord<?, ?> record, Exception ex, int attempt) {
                metrics.attemptFailed();
                log.warn("Attempt {} failed for {}-{}@{}: {}", attempt, record.topic(), record.partition(), record.offset(), ex.toString());
            }
        });
        return handler;
    }
}
