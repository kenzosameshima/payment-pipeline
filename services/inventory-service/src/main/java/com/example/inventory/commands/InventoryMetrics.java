package com.example.inventory.commands;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** Command outcomes, exposed at /actuator/prometheus as {@code inventory_commands_total{outcome}}. */
@Component
public class InventoryMetrics {

    private final MeterRegistry registry;

    public InventoryMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** Counted after the handler's transaction has committed. */
    void commandHandled(String outcome) {
        registry.counter("inventory.commands", "outcome", outcome).increment();
    }
}
