package com.example.payments.support;

import com.example.provider.ProviderSimulator;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Real PostgreSQL for integration tests. The idempotency and locking guarantees depend on
 * PostgreSQL semantics (aborted transactions after a constraint violation, blocking unique
 * index inserts), which an in-memory H2 database does not reproduce faithfully.
 *
 * Spring caches the application context across test classes, so the container is shared.
 */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestConfig {

    @Bean
    @ServiceConnection
    PostgreSQLContainer<?> postgresContainer() {
        return new PostgreSQLContainer<>("postgres:16-alpine");
    }

    /** The payment provider, over real HTTP; each context has its own. */
    @Bean
    ProviderSimulator providerSimulator() {
        return ProviderSimulator.start(0);
    }

    @Bean
    DynamicPropertyRegistrar providerUrl(ProviderSimulator provider) {
        return registry -> registry.add("payments.provider.base-url", provider::url);
    }
}
