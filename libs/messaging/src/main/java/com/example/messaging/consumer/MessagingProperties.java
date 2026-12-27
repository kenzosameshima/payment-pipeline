package com.example.messaging.consumer;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param consumer how a failing message is retried before it is dead-lettered
 * @param dedup    how long the record of applied messages is kept
 */
@ConfigurationProperties(prefix = "messaging")
public record MessagingProperties(
        @DefaultValue Consumer consumer,
        @DefaultValue Dedup dedup) {

    /**
     * Retries block the partition, so the messages of one key are never reordered by a failing one. The
     * whole schedule has to fit inside the consumer's max.poll.interval.ms (5 minutes by default).
     */
    public record Consumer(@DefaultValue Retry retry) {
    }

    /**
     * @param maxRetries      attempts after the first failure; not counted while the database is unavailable
     * @param initialInterval wait before the first retry
     * @param multiplier      growth factor between retries
     * @param maxInterval     upper bound for one wait
     */
    public record Retry(
            @DefaultValue("5") int maxRetries,
            @DefaultValue("500ms") Duration initialInterval,
            @DefaultValue("2.0") double multiplier,
            @DefaultValue("10s") Duration maxInterval) {
    }

    /**
     * @param retention keep this longer than the topic's own retention (7 days by default in Kafka).
     *                  Services that also guard on a business key (a unique payment id, an order id) stay
     *                  correct even after the record is purged.
     */
    public record Dedup(@DefaultValue("7d") Duration retention) {
    }
}
