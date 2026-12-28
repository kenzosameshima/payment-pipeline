package com.example.payments.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Payments for no order. Callers could make them over HTTP once, and the ones that exist can still be finished, so
 * these are rows as that version left them: CREATED, by {@value #MADE_BY}.
 */
public final class OrderlessPayments {

    public static final String MADE_BY = "mary";

    private OrderlessPayments() {
    }

    /** 125.50 USD, for the reference ORDER-1. */
    public static String create(JdbcTemplate jdbc) {
        return create(jdbc, "ORDER-1", "125.5", "USD");
    }

    public static String create(JdbcTemplate jdbc, String merchantReference, String amount, String currency) {
        UUID id = UUID.randomUUID();
        // The settings are what the history takes the cause from; they last as long as this statement's transaction.
        jdbc.update("""
                WITH cause AS (SELECT set_config('audit.cause', 'HTTP', TRUE), set_config('audit.actor', ?, TRUE))
                INSERT INTO payments (id, merchant_reference, amount, currency, status, created_at, updated_at, owner)
                SELECT ?, ?, ?, ?, 'CREATED', now(), now(), ? FROM cause""",
                MADE_BY, id, merchantReference, new BigDecimal(amount), currency, MADE_BY);
        return id.toString();
    }
}
