package com.example.messaging.consumer;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * What the error handler did, exposed at /actuator/prometheus. A rising
 * {@code messaging_consumer_dead_lettered_total} needs a person.
 */
public class ConsumerMetrics {

    private final MeterRegistry registry;

    public ConsumerMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** One failed processing attempt (the first try and each retry count separately). */
    void attemptFailed(String topic) {
        registry.counter("messaging.consumer.attempt.failures", "topic", topic).increment();
    }

    void deadLettered(String topic) {
        registry.counter("messaging.consumer.dead.lettered", "topic", topic).increment();
    }
}
