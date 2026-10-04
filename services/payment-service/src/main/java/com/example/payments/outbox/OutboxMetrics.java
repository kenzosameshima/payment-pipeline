package com.example.payments.outbox;

import com.example.payments.service.Timestamps;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;

/**
 * Relay health, exposed at /actuator/prometheus.
 *
 * Alert on {@code outbox_oldest_pending_age_seconds}, not on the pending count: a handful of events
 * stuck for an hour is an outage, while a large count that drains within a second is not.
 */
@Component
public class OutboxMetrics {

    private final Counter published;
    private final Counter failures;

    public OutboxMetrics(MeterRegistry registry, OutboxEventRepository repository) {
        this.published = Counter.builder("outbox.events.published")
                .description("Events the broker has acknowledged")
                .register(registry);
        this.failures = Counter.builder("outbox.publish.failures")
                .description("Publish attempts the broker did not acknowledge")
                .register(registry);

        Gauge.builder("outbox.events.pending", repository, OutboxEventRepository::countByPublishedAtIsNull)
                .description("Events written but not yet published")
                .register(registry);
        Gauge.builder("outbox.oldest.pending.age.seconds", repository, OutboxMetrics::oldestPendingAgeSeconds)
                .description("Age of the oldest event still waiting to be published; 0 when none are")
                .baseUnit("seconds")
                .register(registry);
    }

    void published(int count) {
        if (count > 0) {
            published.increment(count);
        }
    }

    void publishFailed() {
        failures.increment();
    }

    private static double oldestPendingAgeSeconds(OutboxEventRepository repository) {
        OffsetDateTime oldest = repository.findOldestUnpublishedCreatedAt();
        return oldest == null ? 0 : Duration.between(oldest, Timestamps.now()).toMillis() / 1000.0;
    }
}
