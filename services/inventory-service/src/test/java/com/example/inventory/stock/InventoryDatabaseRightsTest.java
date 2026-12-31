package com.example.inventory.stock;

import com.example.inventory.commands.InventoryCommandHandler.Outcome;
import com.example.inventory.commands.InventoryCommandHandler;
import com.example.inventory.support.Commands;
import com.example.messaging.MessagingTime;
import com.example.messaging.consumer.ProcessedMessages;
import com.example.messaging.outbox.OutboxRepository;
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
@SpringBootTest(properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
class InventoryDatabaseRightsTest {

    private static final String APP_USER = "inventory_app";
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
    private InventoryRepository inventory;
    @Autowired
    private InventoryCommandHandler handler;
    @Autowired
    private OutboxRepository outbox;
    @Autowired
    private ProcessedMessages processedMessages;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void theServiceCanDoItsWork() {
        UUID order = UUID.randomUUID();
        inventory.setAvailable("WIDGET-1", 5, "olga", MessagingTime.now());
        inventory.setAvailable("WIDGET-1", 10, "olga", MessagingTime.now());
        assertThat(handler.handle(Commands.reserve(order, new Item("WIDGET-1", 4)))).isEqualTo(Outcome.RESERVED);
        assertThat(handler.handle(Commands.release(order))).isEqualTo(Outcome.RELEASED);
        assertThat(inventory.findStock("WIDGET-1")).contains(new StockLevel("WIDGET-1", 10, 0));
        assertThat(inventory.changes("WIDGET-1")).hasSize(2);

        outbox.markPublished(outbox.findUnpublished(100).stream().map(event -> event.id()).toList(), MessagingTime.now());
        assertThat(outbox.deletePublishedBefore(MessagingTime.now().plusMinutes(1))).as("published events that expire").isPositive();
        assertThat(processedMessages.purgeBefore(MessagingTime.now().plusMinutes(1))).as("applied commands that expire").isPositive();
    }

    /** Only what expires is deleted. */
    @Test
    void rowsAreDeletedOnlyFromWhereTheServiceDeletesThem() {
        List<String> deletable = jdbc.queryForList("""
                SELECT c.relname FROM pg_class c
                WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND has_table_privilege(c.oid, 'DELETE')
                ORDER BY c.relname""", String.class);

        assertThat(deletable).containsExactly("outbox_events", "processed_events");
    }

    @Test
    void whatTheServiceNeverDoesIsRefused() {
        for (String statement : List.of(
                "DELETE FROM stock",
                "DELETE FROM reservations",
                "DELETE FROM reservation_items",
                "DELETE FROM stock_changes",
                "UPDATE stock_changes SET changed_by = 'somebody else'",
                "TRUNCATE stock_changes")) {
            assertThatThrownBy(() -> jdbc.execute(statement)).as(statement).isInstanceOf(DataAccessException.class)
                    .rootCause().hasMessageContaining("permission denied");
        }
    }
}
