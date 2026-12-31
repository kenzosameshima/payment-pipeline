package com.example.payments.provider;

import com.example.payments.PaymentProcessingApiApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a service does when nobody tells it where its database is: nothing. It must not log in as the owner by itself, nor
 * change tables (docs/adr/0009-least-privilege.md). The owner's password for a development machine is still in the jar, in
 * application-local.yml, but only the profile "local" reads it. The files are read as they are packaged, without what the
 * tests of a module add to them.
 */
class DefaultProfileTest {

    @Configuration(proxyBeanMethods = false)
    static class Nothing {
    }

    @Test
    void theServiceDoesNotStartWithoutADatabase() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(PaymentProcessingApiApplication.class).bannerMode(Banner.Mode.OFF)
                .run("--spring.config.location=classpath:/", "--server.port=0").close())
                .hasStackTraceContaining("Failed to determine suitable jdbc url");
    }

    @ParameterizedTest
    @ValueSource(strings = {"order-service", "payment-service", "inventory-service", "ledger-service"})
    void byDefaultAServiceKnowsNoDatabaseAndNoBrokerAndDoesNotMigrate(String service) {
        settingsOf(service, settings -> {
            assertThat(settings.getProperty("spring.datasource.url")).isNull();
            assertThat(settings.getProperty("spring.datasource.username")).isNull();
            assertThat(settings.getProperty("spring.datasource.password")).isNull();
            assertThat(settings.getProperty("spring.kafka.bootstrap-servers")).isNull();
            assertThat(settings.getProperty("spring.flyway.enabled")).isEqualTo("false");
            assertThat(settings.getProperty("spring.application.name")).as("the file was read").isEqualTo(service);
            if (service.equals("payment-service")) {
                assertThat(settings.getProperty("payments.provider.api-key")).isEmpty();
                assertThat(settings.getProperty("payments.provider.allow-unauthenticated")).isNull();
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"order-service", "payment-service", "inventory-service", "ledger-service"})
    void theLocalProfileUsesTheLocalStackAsTheOwner(String service) {
        settingsOf(service, settings -> {
            assertThat(settings.getProperty("spring.datasource.url")).startsWith("jdbc:postgresql://localhost:");
            assertThat(settings.getProperty("spring.datasource.username")).endsWith("_user");
            assertThat(settings.getProperty("spring.datasource.password")).isNotBlank();
            assertThat(settings.getProperty("spring.kafka.bootstrap-servers")).isEqualTo("localhost:19092");
            assertThat(settings.getProperty("spring.flyway.enabled")).isEqualTo("true");
            if (service.equals("payment-service")) {
                assertThat(settings.getProperty("payments.provider.api-key")).isNotBlank();
            }
        }, "local");
    }

    private static void settingsOf(String service, Consumer<Environment> check, String... profiles) {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(Nothing.class).web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF).profiles(profiles)
                .run("--spring.config.location=file:../" + service + "/src/main/resources/")) {
            check.accept(context.getEnvironment());
        }
    }
}
