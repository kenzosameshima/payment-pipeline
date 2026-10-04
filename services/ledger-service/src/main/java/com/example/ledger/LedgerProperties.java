package com.example.ledger;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param topic the topic of payment events; failed events go to {@code <topic>.DLT}
 * @param dedup how long the record of applied events is kept
 * @param retry how a failing event is retried before it is dead-lettered
 */
@ConfigurationProperties(prefix = "ledger")
public record LedgerProperties(
        @DefaultValue("payment.events") String topic,
        @DefaultValue Dedup dedup,
        @DefaultValue Retry retry) {

    /**
     * @param retention keep this longer than the topic's own retention (7 days by default in Kafka).
     *                  Even after it passes, redelivering an old settlement cannot double count: the
     *                  ledger entry's unique payment id still rejects it.
     */
    public record Dedup(@DefaultValue("7d") Duration retention) {
    }

    /**
     * Retries block the partition, so events of one payment are never reordered by a failing one. The
     * whole schedule has to fit inside the consumer's max.poll.interval.ms (5 minutes by default).
     *
     * @param maxRetries      attempts after the first failure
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
}
