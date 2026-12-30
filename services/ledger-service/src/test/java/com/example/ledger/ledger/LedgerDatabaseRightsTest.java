package com.example.ledger.ledger;

import com.example.ledger.ledger.LedgerService.Outcome;
import com.example.ledger.support.Events;
import com.example.messaging.MessagingTime;
import com.example.messaging.consumer.ProcessedMessages;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The service as it is deployed: logged in as the user that the scripts in database/ make, which owns nothing. It must be able to do all it
 * does, and nothing it never does.
 */
@SpringBootTest(properties = "spring.kafka.listener.auto-startup=false")
class LedgerDatabaseRightsTest {

    private static final String APP_USER = "ledger_app";
    private static final String APP_PASSWORD = "app_pass";

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    /** Migrates as the owner and starts the service as its own user, like docker-compose.yml. */
    @DynamicPropertySource
    static void logInAsTheServicesUser(DynamicPropertyRegistry registry) {
        POSTGRES.start();
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration", "filesystem:../../database")
                .placeholders(Map.of("app_user", APP_USER, "app_password", APP_PASSWORD))
                .load().migrate();
        registry.add("spring.flyway.enabled", () -> false);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> APP_USER);
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
    }

    @Autowired
    private LedgerService ledger;
    @Autowired
    private LedgerRepository repository;
    @Autowired
    private ProcessedMessages processedMessages;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void theServiceCanDoItsWork() {
        UUID payment = UUID.randomUUID();
        assertThat(ledger.handle(Events.settled(UUID.randomUUID(), payment, "10", "USD"))).isEqualTo(Outcome.APPLIED);
        assertThat(ledger.handle(Events.refunded(UUID.randomUUID(), payment, "10", "USD"))).isEqualTo(Outcome.APPLIED);
        assertThat(repository.balances()).singleElement().satisfies(balance -> assertThat(balance.total()).isZero());

        assertThat(processedMessages.purgeBefore(MessagingTime.now().plusMinutes(1))).as("applied events that expire").isEqualTo(2);
    }

    /** Only what expires is deleted. */
    @Test
    void rowsAreDeletedOnlyFromWhereTheServiceDeletesThem() {
        List<String> deletable = jdbc.queryForList("""
                SELECT c.relname FROM pg_class c
                WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND has_table_privilege(c.oid, 'DELETE')
                ORDER BY c.relname""", String.class);

        assertThat(deletable).containsExactly("processed_events");
    }

    @Test
    void whatTheServiceNeverDoesIsRefused() {
        for (String statement : List.of(
                "DELETE FROM balances",
                "DELETE FROM journal_entries",
                "DELETE FROM journal_postings",
                "UPDATE journal_postings SET amount = 1")) {
            assertThatThrownBy(() -> jdbc.execute(statement)).as(statement).isInstanceOf(DataAccessException.class)
                    .rootCause().hasMessageContaining("permission denied");
        }
    }
}
