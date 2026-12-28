package com.example.orders.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;

/** Sets prices for tests that are about something else. The latest price of a SKU is the one that counts. */
public final class Prices {

    private Prices() {
    }

    public static void set(JdbcTemplate jdbc, String sku, String currency, String unitPrice) {
        jdbc.update("INSERT INTO prices (sku, currency, unit_price, set_by, set_at) VALUES (?, ?, ?, 'test', now())",
                sku, currency, new BigDecimal(unitPrice));
    }
}
