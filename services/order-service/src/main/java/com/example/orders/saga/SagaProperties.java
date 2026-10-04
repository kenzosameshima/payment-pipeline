package com.example.orders.saga;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * How long the saga waits for each participant, and how often it retries before it gives up.
 *
 * @param timeouts       how long each wait lasts before it counts as stuck
 * @param maxRetries     how many times a settlement or a compensation is re-sent before the order goes to
 *                       NEEDS_ATTENTION
 * @param timeoutBatchSize orders handled per timeout scan
 */
@ConfigurationProperties(prefix = "saga")
public record SagaProperties(
        @DefaultValue Timeouts timeouts,
        @DefaultValue("3") int maxRetries,
        @DefaultValue("50") int timeoutBatchSize) {

    /**
     * @param payment      wait for AuthorizePayment to be answered
     * @param stock        wait for ReserveStock to be answered
     * @param settlement   wait for SettlePayment to be answered, per attempt
     * @param compensation wait for the undoing steps to be answered, per attempt
     */
    public record Timeouts(
            @DefaultValue("30s") Duration payment,
            @DefaultValue("30s") Duration stock,
            @DefaultValue("30s") Duration settlement,
            @DefaultValue("30s") Duration compensation) {
    }
}
