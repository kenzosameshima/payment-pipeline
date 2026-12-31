package com.example.orders.order;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V9 protects the orders it finds as well as new ones, and lets their sagas go on. */
@Testcontainers
class OrderProtectionMigrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void protectsWhatWasOrderedBefore() {
        DriverManagerDataSource database = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(database);
        Flyway.configure().dataSource(database).target("8").load().migrate();
        UUID old = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, idempotency_key, request_fingerprint, amount, currency, status, created_at, updated_at)
                VALUES (?, 'key-1', 'f', 10, 'USD', 'AWAITING_STOCK', now(), now())""", old);
        jdbc.update("INSERT INTO order_items (order_id, sku, quantity) VALUES (?, 'WIDGET-1', 2)", old);

        Flyway.configure().dataSource(database).load().migrate();

        assertThatThrownBy(() -> jdbc.update("UPDATE orders SET amount = 1 WHERE id = ?", old)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE order_items SET unit_price = 1 WHERE order_id = ?", old)).isInstanceOf(DataAccessException.class);
        assertThat(jdbc.update("UPDATE orders SET status = 'AWAITING_SETTLEMENT', updated_at = now() WHERE id = ?", old)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT quantity FROM order_items WHERE order_id = ?", Integer.class, old)).isEqualTo(2);
    }
}
