package com.example.observability;

import io.micrometer.observation.ObservationPredicate;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.NoopTracerAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * Adds to Spring Boot's tracing what the services need: {@link Traces}, and silence about what would bury the orders.
 * Health checks, scrapes and polling jobs run several times a second and would each be a trace.
 */
@AutoConfiguration(before = ObservationAutoConfiguration.class,
        after = {OpenTelemetryTracingAutoConfiguration.class, MicrometerTracingAutoConfiguration.class, NoopTracerAutoConfiguration.class})
public class ObservabilityAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    Traces traces(ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator) {
        return new Traces(tracer.getIfAvailable(() -> Tracer.NOOP), propagator.getIfAvailable(() -> Propagator.NOOP));
    }

    /**
     * Scheduled jobs mostly find nothing to do; what they do find continues the trace it came from. Spring Security would
     * add several steps to every request, and its own trace to every request that has none.
     */
    @Bean
    ObservationPredicate noPollingOrSecuritySteps() {
        return (name, context) -> !name.equals("tasks.scheduled.execution") && !name.startsWith("spring.security.");
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(ServerRequestObservationContext.class)
    static class HttpConfiguration {

        @Bean
        ObservationPredicate noActuatorRequests() {
            return (name, context) -> !(context instanceof ServerRequestObservationContext request)
                    || request.getCarrier() == null
                    || !request.getCarrier().getRequestURI().startsWith("/actuator/");
        }
    }
}
