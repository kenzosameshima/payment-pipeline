package com.example.payments.provider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the worker. Several instances can: an operation is taken by one of them at a time. */
@Component
@ConditionalOnProperty(name = "payments.provider.worker.enabled", matchIfMissing = true)
public class ProviderSchedule {

    private static final Logger log = LoggerFactory.getLogger(ProviderSchedule.class);

    private final ProviderWorker worker;

    public ProviderSchedule(ProviderWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${payments.provider.worker.poll-interval:200ms}")
    public void poll() {
        try {
            worker.startReady();
        } catch (RuntimeException ex) {
            // Never let a failure end the schedule: the next run retries.
            log.error("Provider worker run failed", ex);
        }
    }
}
