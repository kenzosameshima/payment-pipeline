package com.example.orders.order;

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

/** V3 has to keep the orders placed before they had an owner, without handing them to anybody. */
@Testcontainers
class OrderOwnerMigrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void keepsOldOrdersWithoutAnOwnerAndMakesKeysUniquePerOwner() {
        DriverManagerDataSource database = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(database);
        Flyway.configure().dataSource(database).target("2").load().migrate();
        UUID old = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, idempotency_key, request_fingerprint, amount, currency, status, created_at, updated_at)
                VALUES (?, 'key-1', 'f', 10, 'USD', 'CONFIRMED', now(), now())""", old);

        Flyway.configure().dataSource(database).load().migrate();

        assertThat(jdbc.queryForMap("SELECT owner, status, idempotency_key FROM orders WHERE id = ?", old))
                .containsEntry("owner", null).containsEntry("status", "CONFIRMED").containsEntry("idempotency_key", "key-1");
        order(jdbc, "alice", "key-2");
        order(jdbc, "bob", "key-2");
        assertThatThrownBy(() -> order(jdbc, "alice", "key-2")).isInstanceOf(DuplicateKeyException.class);
    }

    private static void order(JdbcTemplate jdbc, String owner, String key) {
        jdbc.update("""
                INSERT INTO orders (id, owner, idempotency_key, request_fingerprint, amount, currency, status, created_at, updated_at)
                VALUES (?, ?, ?, 'f', 10, 'USD', 'CONFIRMED', now(), now())""", UUID.randomUUID(), owner, key);
    }
}
