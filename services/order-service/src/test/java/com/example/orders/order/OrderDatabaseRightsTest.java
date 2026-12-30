package com.example.orders.order;

import com.example.httpsecurity.Caller;
import com.example.messaging.MessagingTime;
import com.example.messaging.consumer.ProcessedMessages;
import com.example.messaging.outbox.OutboxRepository;
import com.example.orders.api.CreateOrderRequest.ItemRequest;
import com.example.orders.api.CreateOrderRequest;
import com.example.orders.saga.OrderSaga;
import com.example.orders.support.Events;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The service as it is deployed: logged in as the user that the scripts in database/ make, which owns nothing. It must be able to do all it
 * does, and nothing it never does.
 */
@SpringBootTest(properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false", "saga.timeout-scan.enabled=false"})
class OrderDatabaseRightsTest {

    private static final String APP_USER = "order_app";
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
    private OrderService orders;
    @Autowired
    private OrderSaga saga;
    @Autowired
    private PriceRepository prices;
    @Autowired
    private OutboxRepository outbox;
    @Autowired
    private ProcessedMessages processedMessages;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void theServiceCanDoItsWork() {
        prices.add(new Price("WIDGET-1", "USD", new BigDecimal("62.75"), MessagingTime.now()), "paula");
        UUID paid = placed();
        UUID payment = UUID.randomUUID();
        saga.on(Events.paymentAuthorized(paid, payment));
        saga.on(Events.stockReserved(paid));
        saga.on(Events.paymentSettled(paid, payment));
        saga.refund(paid, "olga", "sent back");
        UUID late = placed();
        jdbc.update("UPDATE orders SET deadline_at = now() - interval '5 seconds' WHERE id = ?", late);
        saga.expireOverdue();

        assertThat(orders.history(paid)).extracting(OrderStatusChanges.Change::statusAfter).containsExactly(OrderStatus.AWAITING_PAYMENT,
                OrderStatus.AWAITING_STOCK, OrderStatus.AWAITING_SETTLEMENT, OrderStatus.CONFIRMED, OrderStatus.CANCELLING);
        assertThat(orders.interventions(paid)).hasSize(1);
        assertThat(orders.history(late)).extracting(OrderStatusChanges.Change::statusAfter).last().isEqualTo(OrderStatus.CANCELLING);

        outbox.markPublished(outbox.findUnpublished(100).stream().map(event -> event.id()).toList(), MessagingTime.now());
        assertThat(outbox.deletePublishedBefore(MessagingTime.now().plusMinutes(1))).as("published events that expire").isPositive();
        assertThat(processedMessages.purgeBefore(MessagingTime.now().plusMinutes(1))).as("applied events that expire").isPositive();
    }

    private UUID placed() {
        CreateOrderRequest request = new CreateOrderRequest(List.of(new ItemRequest("WIDGET-1", 2)), null, "USD");
        return orders.place(new Caller("alice", Set.of()), request, "key-" + UUID.randomUUID()).id();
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
                "DELETE FROM orders",
                "DELETE FROM order_items",
                "UPDATE order_items SET unit_price = 0.01",
                "UPDATE orders SET amount = 0.01",
                "UPDATE orders SET currency = 'JPY'",
                "UPDATE orders SET owner = 'mallory'",
                "UPDATE orders SET idempotency_key = 'k'",
                "UPDATE orders SET request_fingerprint = 'f'",
                "UPDATE orders SET created_at = now()",
                "UPDATE orders SET id = gen_random_uuid()",
                "UPDATE orders SET status = 'CONFIRMED', amount = 0.01")) {
            assertThatThrownBy(() -> jdbc.execute(statement)).as(statement).isInstanceOf(DataAccessException.class)
                    .rootCause().hasMessageContaining("permission denied");
        }
    }
}
