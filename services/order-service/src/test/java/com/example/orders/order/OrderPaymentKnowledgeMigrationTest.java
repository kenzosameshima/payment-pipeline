package com.example.orders.order;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V5 cannot know what happened to the money of the orders it finds, so it must not claim to. */
@Testcontainers
class OrderPaymentKnowledgeMigrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void keepsWhatIsPendingAndSaysNothingAboutTheMoneyOfOldOrders() {
        DriverManagerDataSource database = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(database);
        Flyway.configure().dataSource(database).target("4").load().migrate();
        UUID stuck = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, idempotency_key, request_fingerprint, amount, currency, status, failure_reason,
                                    void_payment_pending, release_stock_pending, created_at, updated_at)
                VALUES (?, 'key-1', 'f', 10, 'USD', 'NEEDS_ATTENTION', 'must be refunded', TRUE, TRUE, now(), now())""", stuck);

        Flyway.configure().dataSource(database).load().migrate();

        assertThat(jdbc.queryForMap("SELECT * FROM orders WHERE id = ?", stuck))
                .containsEntry("status", "NEEDS_ATTENTION").containsEntry("failure_reason", "must be refunded")
                .containsEntry("void_payment_pending", true).containsEntry("release_stock_pending", true)
                .containsEntry("payment_taken", false).containsEntry("refund_payment_pending", false).containsEntry("payment_undo_failed", false);
        assertThatThrownBy(() -> jdbc.update("UPDATE orders SET refund_payment_pending = TRUE WHERE id = ?", stuck))
                .as("a payment is voided or refunded, never both").isInstanceOf(DataIntegrityViolationException.class);
    }
}
