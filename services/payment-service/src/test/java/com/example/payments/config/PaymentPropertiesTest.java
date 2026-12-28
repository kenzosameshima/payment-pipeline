package com.example.payments.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The authorization limits, read the way the service reads them. A configuration that cannot be right stops it. */
class PaymentPropertiesTest {

    private final ApplicationContextRunner nothingConfigured = new ApplicationContextRunner().withUserConfiguration(Config.class);
    private final ApplicationContextRunner asShipped = nothingConfigured.withInitializer(new ConfigDataApplicationContextInitializer());

    @EnableConfigurationProperties(PaymentProperties.class)
    static class Config {
    }

    @Test
    void theShippedLimitsFitTheirCurrency() {
        asShipped.run(context -> assertThat(context.getBean(PaymentProperties.class).authorizationLimits())
                .containsOnly(
                        Map.entry("USD", new BigDecimal("10000.00")),
                        Map.entry("BRL", new BigDecimal("50000.00")),
                        Map.entry("EUR", new BigDecimal("8000.00")),
                        Map.entry("GBP", new BigDecimal("7000.00")),
                        Map.entry("JPY", new BigDecimal("1000000")),
                        Map.entry("KWD", new BigDecimal("3000.000"))));
    }

    /** The binder reads the currency of an environment variable in lower case. */
    @Test
    void anEnvironmentVariableChangesALimitOrAddsACurrency() {
        asShipped.withInitializer(context -> context.getEnvironment().getPropertySources().replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(
                                "PAYMENTS_AUTHORIZATIONLIMITS_USD", "500.00",
                                "PAYMENTS_AUTHORIZATIONLIMITS_CHF", "9000.00"))))
                .run(context -> assertThat(context.getBean(PaymentProperties.class).authorizationLimits())
                        .containsEntry("USD", new BigDecimal("500.00"))
                        .containsEntry("CHF", new BigDecimal("9000.00"))
                        .containsEntry("JPY", new BigDecimal("1000000"))
                        .hasSize(7));
    }

    @Test
    void theServiceDoesNotStartWithoutAnyLimit() {
        nothingConfigured.run(context -> assertThat(context).getFailure()
                .hasStackTraceContaining("payments.authorization-limits needs at least one currency"));
    }

    @ParameterizedTest
    @CsvSource({"ZZZ, 100", "XXX, 100", "USD, -1", "USD, 10.001", "JPY, 1000.5"})
    void theServiceDoesNotStartWithALimitThatCannotBeRight(String currency, String limit) {
        nothingConfigured.withPropertyValues("payments.authorization-limits." + currency + "=" + limit)
                .run(context -> assertThat(context).getFailure()
                        .hasStackTraceContaining("payments.authorization-limits." + currency + " cannot be " + limit));
    }

    @Test
    void theServiceDoesNotStartWithTwoLimitsForOneCurrency() {
        nothingConfigured.withPropertyValues("payments.authorization-limits[USD]=100", "payments.authorization-limits[usd]=200")
                .run(context -> assertThat(context).hasFailed());
    }
}
