package com.example.payments.repository;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** V7 has to tell the payments of orders from the others in data written before there was a column for it. */
@Testcontainers
class OrderIdMigrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void linksOnlyThePaymentsThatWereMadeByCommand() {
        DriverManagerDataSource database = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(database);
        Flyway.configure().dataSource(database).target("6").load().migrate();
        UUID orderId = UUID.randomUUID();
        UUID byCommand = payment(jdbc, orderId.toString());
        UUID byHttp = payment(jdbc, "ORDER-1001");
        // Over HTTP, with an order's id as its reference: its idempotency key gives it away.
        UUID byHttpPosingAsTheOrder = payment(jdbc, orderId.toString());
        jdbc.update("""
                INSERT INTO idempotency_records (operation, idempotency_key, status, payment_id, created_at, updated_at)
                VALUES ('CREATE_PAYMENT', 'key-1', 'COMPLETED', ?, now(), now())""", byHttpPosingAsTheOrder);

        Flyway.configure().dataSource(database).load().migrate();

        assertThat(orderIdOf(jdbc, byCommand)).isEqualTo(orderId);
        assertThat(orderIdOf(jdbc, byHttp)).isNull();
        assertThat(orderIdOf(jdbc, byHttpPosingAsTheOrder)).isNull();
    }

    private static UUID payment(JdbcTemplate jdbc, String merchantReference) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payments (id, merchant_reference, amount, currency, status, created_at, updated_at)
                VALUES (?, ?, 10, 'USD', 'AUTHORIZED', now(), now())""", id, merchantReference);
        return id;
    }

    private static UUID orderIdOf(JdbcTemplate jdbc, UUID paymentId) {
        return jdbc.queryForObject("SELECT order_id FROM payments WHERE id = ?", UUID.class, paymentId);
    }
}
