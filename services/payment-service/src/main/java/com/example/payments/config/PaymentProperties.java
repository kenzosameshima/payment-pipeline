package com.example.payments.config;

import com.example.payments.domain.CurrencyDecimals;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * @param authorizationLimits the largest amount that can be authorized in each currency, by its code, by command or over
 *                            HTTP. A larger one is declined, and so is any amount in a currency that is not here. It
 *                            stands in for a real risk decision and gives the order saga a failure to compensate for,
 *                            without a second system.
 */
@ConfigurationProperties(prefix = "payments")
public record PaymentProperties(Map<String, BigDecimal> authorizationLimits) {

    private static final String NAME = "payments.authorization-limits";

    public PaymentProperties {
        if (authorizationLimits == null || authorizationLimits.isEmpty()) {
            throw new IllegalArgumentException(NAME + " needs at least one currency");
        }
        Map<String, BigDecimal> byCurrency = new HashMap<>();
        authorizationLimits.forEach((name, limit) -> {
            // An environment variable that overrides USD arrives as usd, next to the USD it overrides, with the same value.
            String currency = name.toUpperCase(Locale.ROOT);
            if (limit.signum() < 0 || !CurrencyDecimals.allow(limit, currency)) {
                throw new IllegalArgumentException(NAME + "." + currency + " cannot be " + limit.toPlainString()
                        + ": it takes a currency, and an amount possible in it that is not negative");
            }
            BigDecimal other = byCurrency.put(currency, limit);
            if (other != null && other.compareTo(limit) != 0) {
                throw new IllegalArgumentException(NAME + "." + currency + " is there twice, with different limits");
            }
        });
        authorizationLimits = Map.copyOf(byCurrency);
    }
}
