package com.example.ledger.consumer;

import com.example.ledger.ledger.LedgerService.Outcome;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Consumer health, exposed at /actuator/prometheus.
 *
 * {@code ledger_events_total{outcome}}: applied, duplicate, already_settled, ignored, or
 * dead_lettered. A rising dead_lettered count needs a human; duplicate is expected and harmless.
 */
@Component
public class LedgerMetrics {

    private final MeterRegistry registry;

    public LedgerMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    void outcome(Outcome outcome) {
        count(outcome.name().toLowerCase(Locale.ROOT));
    }

    void deadLettered() {
        count("dead_lettered");
    }

    /** One failed processing attempt (the first try and each retry count separately). */
    void attemptFailed() {
        registry.counter("ledger.event.attempt.failures").increment();
    }

    private void count(String outcome) {
        registry.counter("ledger.events", "outcome", outcome).increment();
    }
}
