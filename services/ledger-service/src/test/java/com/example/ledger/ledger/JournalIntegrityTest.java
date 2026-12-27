package com.example.ledger.ledger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What the database refuses whoever asks, so the statements come from here and not from the service. */
@Testcontainers
class JournalIntegrityTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    private static JdbcTemplate jdbc;
    private static TransactionTemplate transaction;

    @BeforeAll
    static void createJournal() {
        DriverManagerDataSource database = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(database).load().migrate();
        jdbc = new JdbcTemplate(database);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
    }

    @Test
    void acceptsAnEntryThatBalancesWhenItCommits() {
        UUID payment = UUID.randomUUID();

        transaction.executeWithoutResult(status -> {
            entry(payment);
            posting(payment, "PROVIDER_RECEIVABLE", "10");
            posting(payment, "SALES", "-7.5");
            posting(payment, "REFUNDS", "-2.5");
        });

        assertThat(postings(payment)).isEqualTo(3);
    }

    @Test
    void refusesAnEntryThatDoesNotBalance() {
        UUID payment = UUID.randomUUID();

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            entry(payment);
            posting(payment, "PROVIDER_RECEIVABLE", "10");
            posting(payment, "SALES", "-9.9999");
        })).hasStackTraceContaining("does not balance: its postings add up to 0.0001");

        assertThat(entries(payment)).isZero();
    }

    @Test
    void refusesAnEntryWithoutPostings() {
        UUID payment = UUID.randomUUID();

        assertThatThrownBy(() -> entry(payment)).hasStackTraceContaining("has no postings");

        assertThat(entries(payment)).isZero();
    }

    @Test
    void refusesAnotherPostingForAnEntryThatIsWritten() {
        UUID payment = settled();

        assertThatThrownBy(() -> posting(payment, "REFUNDS", "1")).hasStackTraceContaining("does not balance");

        assertThat(postings(payment)).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE journal_entries SET merchant_reference = 'ORDER-2'",
            "DELETE FROM journal_entries",
            "UPDATE journal_postings SET amount = 2 * amount",
            "DELETE FROM journal_postings",
            "TRUNCATE journal_postings",
            "TRUNCATE journal_entries CASCADE"})
    void neverChangesWhatIsWritten(String statement) {
        UUID payment = settled();

        assertThatThrownBy(() -> jdbc.update(statement)).hasStackTraceContaining("The journal is only ever added to");

        assertThat(entries(payment)).isEqualTo(1);
        assertThat(postings(payment)).isEqualTo(2);
    }

    private static UUID settled() {
        UUID payment = UUID.randomUUID();
        transaction.executeWithoutResult(status -> {
            entry(payment);
            posting(payment, "PROVIDER_RECEIVABLE", "10");
            posting(payment, "SALES", "-10");
        });
        return payment;
    }

    private static void entry(UUID payment) {
        jdbc.update("""
                INSERT INTO journal_entries (payment_id, kind, event_id, merchant_reference, currency, occurred_at, recorded_at)
                VALUES (?, 'SETTLEMENT', ?, 'ORDER-1', 'USD', now(), now())""", payment, UUID.randomUUID());
    }

    private static void posting(UUID payment, String account, String amount) {
        jdbc.update("""
                INSERT INTO journal_postings (entry_id, account, amount, currency)
                SELECT id, ?, ?::numeric, currency FROM journal_entries WHERE payment_id = ?""", account, amount, payment);
    }

    private static long entries(UUID payment) {
        return jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE payment_id = ?", Long.class, payment);
    }

    private static long postings(UUID payment) {
        return jdbc.queryForObject("SELECT count(*) FROM journal_postings p JOIN journal_entries e ON e.id = p.entry_id WHERE payment_id = ?",
                Long.class, payment);
    }
}
