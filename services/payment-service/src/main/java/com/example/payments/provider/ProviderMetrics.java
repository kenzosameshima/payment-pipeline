package com.example.payments.provider;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** The number to alert on: operations are retried for ever, so one the provider never answers only shows up as age. */
@Component
class ProviderMetrics {

    ProviderMetrics(MeterRegistry registry, ProviderOperations operations) {
        Gauge.builder("payments.provider.oldest.pending", operations, ProviderOperations::oldestPendingAgeSeconds)
                .description("Age of the oldest operation the payment provider has not answered")
                .baseUnit("seconds")
                .register(registry);
    }
}
