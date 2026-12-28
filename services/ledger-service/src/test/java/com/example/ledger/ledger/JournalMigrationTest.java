package com.example.ledger.ledger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** V3 turns the settled payments into journal entries. It must not change, lose or hide anything. */
@Testcontainers
class JournalMigrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    private final DriverManagerDataSource database =
            new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    private final JdbcTemplate jdbc = new JdbcTemplate(database);

    @BeforeEach
    void databaseBeforeTheJournal() {
        Flyway.configure().dataSource(database).cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(database).target("2").load().migrate();
    }

    @Test
    void keepsEverySettlementAndEveryTotal() {
        settled("11111111-1111-4111-8111-111111111111", "ORDER-1", "10.25", "USD");
        settled("22222222-2222-4222-8222-222222222222", "ORDER-2", "999999999999999.9999", "USD");
        settled("33333333-3333-4333-8333-333333333333", "ORDER-3", "7", "EUR");
        jdbc.update("INSERT INTO balances VALUES ('USD', 1000000000000010.2499, 2), ('EUR', 7, 1)");
        List<Map<String, Object>> settlements = jdbc.queryForList("""
                SELECT payment_id, event_id, merchant_reference, currency, settled_at AS occurred_at, recorded_at, amount
                FROM ledger_entries ORDER BY payment_id""");
        List<Map<String, Object>> balances = balances();

        migrate();

        assertThat(jdbc.queryForList("""
                SELECT payment_id, event_id, merchant_reference, e.currency, occurred_at, recorded_at, amount
                FROM journal_entries e JOIN journal_postings p ON p.entry_id = e.id AND account = 'PROVIDER_RECEIVABLE'
                WHERE kind = 'SETTLEMENT' ORDER BY payment_id""")).isEqualTo(settlements);
        assertThat(jdbc.queryForList("SELECT currency || ' ' || account || ' ' || sum(amount) FROM journal_postings GROUP BY currency, account", String.class))
                .containsExactlyInAnyOrder(
                        "EUR PROVIDER_RECEIVABLE 7.0000", "EUR SALES -7.0000",
                        "USD PROVIDER_RECEIVABLE 1000000000000010.2499", "USD SALES -1000000000000010.2499");
        assertThat(balances()).isEqualTo(balances);
        assertThat(jdbc.queryForObject("SELECT to_regclass('ledger_entries')::text", String.class)).as("the old table").isNull();
    }

    /** A balance that somebody changed, one that lost its entries, entries without a balance, and a wrong count. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "('USD', 11, 1), ('EUR', 7, 1)               | USD: balance 11.0000 of 1, entries 10.0000 of 1",
            "('USD', 10, 1), ('EUR', 7, 1), ('GBP', 3, 1) | GBP: balance 3.0000 of 1, entries 0 of 0",
            "('USD', 10, 1)                              | EUR: balance 0 of 0, entries 7.0000 of 1",
            "('USD', 10, 2), ('EUR', 7, 1)               | USD: balance 10.0000 of 2, entries 10.0000 of 1"})
    void refusesBooksThatAlreadyDisagreeAndLeavesThemAsTheyWere(String balances, String difference) {
        settled("11111111-1111-4111-8111-111111111111", "ORDER-1", "10", "USD");
        settled("22222222-2222-4222-8222-222222222222", "ORDER-2", "7", "EUR");
        jdbc.update("INSERT INTO balances VALUES " + balances);
        List<Map<String, Object>> before = balances();

        assertThatThrownBy(this::migrate).hasMessageContaining(difference);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_entries", Long.class)).isEqualTo(2);
        assertThat(balances()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT to_regclass('journal_entries')::text", String.class)).as("the new table").isNull();

        jdbc.update("DELETE FROM balances");
        jdbc.update("INSERT INTO balances SELECT currency, sum(amount), count(*) FROM ledger_entries GROUP BY currency");
        assertThatCode(this::migrate).as("once somebody has corrected the balances").doesNotThrowAnyException();
    }

    @Test
    void waitsForASettlementThatIsJustBeingWritten() throws Exception {
        try (Connection writing = database.getConnection(); ExecutorService migrating = Executors.newSingleThreadExecutor()) {
            writing.setAutoCommit(false);
            JdbcTemplate older = new JdbcTemplate(new SingleConnectionDataSource(writing, true));
            settled(older, "11111111-1111-4111-8111-111111111111", "ORDER-1", "10", "USD");
            older.update("INSERT INTO balances VALUES ('USD', 10, 1)");

            Future<?> migration = migrating.submit(this::migrate);
            await().atMost(Duration.ofSeconds(30)).until(() ->
                    jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted", Long.class) > 0);
            writing.commit();
            migration.get(30, TimeUnit.SECONDS);
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM journal_entries", Long.class)).isEqualTo(1);
    }

    private void migrate() {
        Flyway.configure().dataSource(database).load().migrate();
    }

    private List<Map<String, Object>> balances() {
        return jdbc.queryForList("SELECT * FROM balances ORDER BY currency");
    }

    /** Each with an event id and times of its own, so that none can pass for another's. */
    private void settled(String paymentId, String reference, String amount, String currency) {
        settled(jdbc, paymentId, reference, amount, currency);
    }

    private static void settled(JdbcTemplate jdbc, String paymentId, String reference, String amount, String currency) {
        jdbc.update("""
                INSERT INTO ledger_entries (payment_id, event_id, merchant_reference, amount, currency, settled_at, recorded_at)
                VALUES (?::uuid, ?, ?, ?::numeric, ?, now() - random() * interval '90 days', now() - random() * interval '9 days')""",
                paymentId, UUID.randomUUID(), reference, amount, currency);
    }
}
