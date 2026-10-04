package com.example.orders.saga;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Looks for orders stuck waiting past their deadline, so a participant that never answers cannot leave an order
 * waiting for ever. Every instance runs it; the scan skips orders another transaction is handling, so they share
 * the work without handling an order twice.
 */
@Component
@ConditionalOnProperty(name = "saga.timeout-scan.enabled", havingValue = "true", matchIfMissing = true)
public class SagaTimeoutScanner {

    private static final Logger log = LoggerFactory.getLogger(SagaTimeoutScanner.class);

    private final OrderSaga saga;

    public SagaTimeoutScanner(OrderSaga saga) {
        this.saga = saga;
    }

    @Scheduled(fixedDelayString = "${saga.timeout-scan.interval:2s}", initialDelayString = "${saga.timeout-scan.initial-delay:2s}")
    public void scan() {
        try {
            int handled = saga.expireOverdue();
            if (handled > 0) {
                log.info("Handled {} overdue order(s)", handled);
            }
        } catch (RuntimeException ex) {
            // Never let a failure end the schedule: the next scan retries.
            log.error("Timeout scan failed", ex);
        }
    }
}
