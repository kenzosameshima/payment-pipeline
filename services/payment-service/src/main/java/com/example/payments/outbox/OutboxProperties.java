package com.example.payments.outbox;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param topic       Kafka topic the relay publishes to
 * @param batchSize   events read per relay run; also bounds how long one run holds a database transaction
 * @param sendTimeout how long to wait for the broker's acknowledgement of one event. Keep it above the
 *                    producer's delivery.timeout.ms so the send always finishes, one way or the other,
 *                    before we give up on it: giving up on a send that is still in flight and retrying
 *                    it would publish a duplicate.
 * @param retention   how long published events are kept before the purge deletes them
 */
@ConfigurationProperties(prefix = "outbox")
public record OutboxProperties(
        @DefaultValue("payment.events") String topic,
        @DefaultValue("100") int batchSize,
        @DefaultValue("15s") Duration sendTimeout,
        @DefaultValue("24h") Duration retention) {
}
