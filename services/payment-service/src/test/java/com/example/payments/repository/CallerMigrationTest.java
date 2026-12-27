package com.example.payments.repository;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V20 has to keep the payments and keys recorded before there were callers, without handing them to anybody. */
@Testcontainers
class CallerMigrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void keepsOldRowsWithoutACallerAndMakesKeysUniquePerCaller() {
        DriverManagerDataSource database = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(database);
        Flyway.configure().dataSource(database).target("8").load().migrate();
        UUID payment = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payments (id, merchant_reference, amount, currency, status, created_at, updated_at)
                VALUES (?, 'ORDER-1001', 10, 'USD', 'CREATED', now(), now())""", payment);
        jdbc.update("""
                INSERT INTO idempotency_records (operation, idempotency_key, status, payment_id, created_at, updated_at)
                VALUES ('CREATE_PAYMENT', 'key-1', 'COMPLETED', ?, now(), now())""", payment);

        Flyway.configure().dataSource(database).load().migrate();

        assertThat(jdbc.queryForMap("SELECT owner, status FROM payments WHERE id = ?", payment))
                .containsEntry("owner", null).containsEntry("status", "CREATED");
        assertThat(jdbc.queryForMap("SELECT caller, payment_id FROM idempotency_records WHERE idempotency_key = 'key-1'"))
                .containsEntry("caller", null).containsEntry("payment_id", payment);
        claim(jdbc, "alice", "key-2");
        claim(jdbc, "bob", "key-2");
        assertThatThrownBy(() -> claim(jdbc, "alice", "key-2")).isInstanceOf(DuplicateKeyException.class);
    }

    private static void claim(JdbcTemplate jdbc, String caller, String key) {
        jdbc.update("""
                INSERT INTO idempotency_records (caller, operation, idempotency_key, status, created_at, updated_at)
                VALUES (?, 'CREATE_PAYMENT', ?, 'PROCESSING', now(), now())""", caller, key);
    }
}
