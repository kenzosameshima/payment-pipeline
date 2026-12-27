package com.example.ledger.consumer;

import com.example.ledger.ledger.LedgerService.Outcome;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Consumer health, exposed at /actuator/prometheus.
 *
 * {@code ledger_events_total{outcome}}: applied, duplicate, already_settled, already_refunded or ignored. Failed attempts and
 * dead letters are counted by the messaging library (messaging_consumer_*); a rising dead-letter count
 * needs a human, while duplicate is expected and harmless.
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

    private void count(String outcome) {
        registry.counter("ledger.events", "outcome", outcome).increment();
    }
}
