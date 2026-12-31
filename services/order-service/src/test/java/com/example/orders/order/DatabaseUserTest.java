package com.example.orders.order;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** The scripts in database/ get the service's user and password from outside. They run as the owner, so neither may become SQL. */
@Testcontainers
class DatabaseUserTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    private final JdbcTemplate owner = new JdbcTemplate(
            new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));

    @ParameterizedTest
    @ValueSource(strings = {"it's", "'; CREATE TABLE injected (id INT); --", "back\\slash", "$$", "$dollar$", "ends with $", "100% %L \"quoted\""})
    void aPasswordIsNeverReadAsSql(String password) {
        migrate("orders_app", password);

        var asTheService = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "orders_app", password));
        assertThat(asTheService.queryForObject("SELECT current_user", String.class)).isEqualTo("orders_app");
        assertThat(owner.queryForObject("SELECT to_regclass('injected')::text", String.class)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Orders_App", "orders-app", "1app", "orders app", "a\"; DROP TABLE orders; --", "o'app", "",
            "a123456789012345678901234567890123456789012345678901234567890123"})
    void aUserWhoseNameIsNotAPlainIdentifierIsRefused(String user) {
        assertThatThrownBy(() -> migrate(user, "app_pass")).hasMessageContaining("app_user must be a plain identifier");

        assertThat(owner.queryForObject("SELECT count(*) FROM pg_roles WHERE rolname = left(?, 63)", Long.class, user)).isZero();
    }

    @Test
    void theOwnerIsNotTheServicesUser() {
        assertThatThrownBy(() -> migrate(POSTGRES.getUsername(), "app_pass")).hasMessageContaining("must not log in as");
    }

    /** PostgreSQL logs the text of a statement that fails. */
    @ParameterizedTest
    @ValueSource(strings = {"Orders_App", "the owner"})
    void aRefusedUserDoesNotLeaveThePasswordInTheLogs(String user) {
        String password = "secret-" + UUID.randomUUID();
        String afterwards = "marker-" + UUID.randomUUID();

        assertThatThrownBy(() -> migrate(user.equals("the owner") ? POSTGRES.getUsername() : user, password))
                .hasMessageContaining("beforeMigrate.sql failed").hasMessageNotContaining(password);

        // Whatever the refusal logged comes before this.
        owner.execute("DO $$ BEGIN RAISE LOG '" + afterwards + "'; END $$");
        await().atMost(Duration.ofSeconds(10)).until(() -> POSTGRES.getLogs().contains(afterwards));
        assertThat(POSTGRES.getLogs()).contains("STATEMENT:").doesNotContain(password);
    }

    private static void migrate(String user, String password) {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration", "filesystem:../../database")
                .placeholders(Map.of("app_user", user, "app_password", password))
                .load().migrate();
    }
}
