package com.example.reconciliation;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Map;

/** Where to read, with which token, and how recent a change may be before it counts as at rest. */
final class Settings {

    private static final String PREFIX = "RECONCILIATION_";
    private static final Duration DEFAULT_GRACE_PERIOD = Duration.ofMinutes(5);

    final URI orders;
    final URI payments;
    final URI ledger;
    final URI provider;
    final String token;
    final Duration gracePeriod;

    private final Map<String, String> environment;

    Settings(Map<String, String> environment) {
        this.environment = environment;
        this.orders = url("ORDERS_URL");
        this.payments = url("PAYMENTS_URL");
        this.ledger = url("LEDGER_URL");
        this.provider = url("PROVIDER_URL");
        this.token = token();
        this.gracePeriod = gracePeriod();
    }

    // There are no default addresses: a forgotten one would compare one environment with another.
    private String required(String name) {
        String value = environment.getOrDefault(PREFIX + name, "").strip();
        if (value.isEmpty()) {
            throw new CannotRunException(PREFIX + name + " is not set");
        }
        return value;
    }

    /** The value is not repeated in the error, because it may have a password in it. */
    private URI url(String name) {
        CannotRunException invalid = new CannotRunException(PREFIX + name + " is not an http or https address without a user, such as http://localhost:8080");
        try {
            URI url = new URI(required(name).replaceAll("/+$", ""));
            if (url.getHost() == null || url.getUserInfo() != null || url.getQuery() != null || url.getFragment() != null
                    || !("http".equals(url.getScheme()) || "https".equals(url.getScheme()))) {
                throw invalid;
            }
            return url;
        } catch (URISyntaxException ex) {
            throw invalid;
        }
    }

    /** Checked here because the HTTP client, given a header it cannot send, quotes it in its exception. */
    private String token() {
        String token = required("TOKEN");
        if (!token.matches("[A-Za-z0-9._~+/=-]+")) {
            throw new CannotRunException(PREFIX + "TOKEN has characters that a token cannot have");
        }
        return token;
    }

    private Duration gracePeriod() {
        String value = environment.getOrDefault(PREFIX + "GRACE_PERIOD", "").strip();
        try {
            Duration period = value.isEmpty() ? DEFAULT_GRACE_PERIOD : Duration.parse(value);
            if (!period.isNegative()) {
                return period;
            }
        } catch (DateTimeParseException ex) {
            // refused below
        }
        throw new CannotRunException(PREFIX + "GRACE_PERIOD is not a duration such as PT5M (5 minutes) or PT30S");
    }
}
