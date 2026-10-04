package com.example.messaging.testapp;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/**
 * A minimal service that uses the library the way a real one does: the auto-configuration is picked up
 * from the classpath, nothing is imported by hand. The actuator is not a dependency of the library, so the
 * test application supplies the meter registry a real service gets from it.
 */
@SpringBootApplication
public class MessagingTestApplication {

    @Bean
    MeterRegistry meterRegistry() {
        return new SimpleMeterRegistry();
    }
}
