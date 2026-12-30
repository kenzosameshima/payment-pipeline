package com.example.payments.repository;

import com.example.messaging.MessagingTime;
import com.example.messaging.consumer.ProcessedMessages;
import com.example.messaging.outbox.OutboxRepository;
import com.example.payments.commands.PaymentCommandHandler;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.provider.ProviderWorker;
import com.example.payments.support.Commands;
import com.example.payments.support.OrderlessPayments;
import com.example.payments.support.PaymentApi;
import com.example.provider.ProviderSimulator;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The service as it is deployed: logged in as the user that the scripts in database/ make, which owns nothing. It must be able to do all it
 * does, and nothing it never does.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false", "payments.provider.worker.enabled=false"})
class PaymentDatabaseRightsTest {

    private static final String APP_USER = "payments_app";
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
        registry.add("payments.provider.base-url", ProviderSimulator.start(0)::url);
    }

    @Autowired
    private PaymentCommandHandler commands;
    @Autowired
    private ProviderWorker worker;
    @Autowired
    private PaymentRepository payments;
    @Autowired
    private TestRestTemplate http;
    @Autowired
    private OutboxRepository outbox;
    @Autowired
    private ProcessedMessages processedMessages;
    @Autowired
    private JdbcTemplate jdbc;

    /** Hibernate writes every updatable column of a payment it saves, changed or not, so the entity has to agree with the rights. */
    @Test
    void theServiceCanDoItsWork() {
        UUID order = UUID.randomUUID();
        commands.handle(Commands.authorize(order, "10", "USD"));
        worker.runReady();
        commands.handle(Commands.settle(order));
        worker.runReady();
        commands.handle(Commands.refund(order));
        worker.runReady();
        assertThat(payments.findByOrderId(order).orElseThrow().getStatus()).isEqualTo(PaymentStatus.REFUNDED);

        UUID cancelled = UUID.randomUUID();
        commands.handle(Commands.voidPayment(cancelled));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM voided_orders WHERE order_id = ?", Long.class, cancelled)).isEqualTo(1);

        UUID overTheLimit = UUID.randomUUID();
        commands.handle(Commands.authorize(overTheLimit, "1000000", "USD"));
        assertThat(payments.findByOrderId(overTheLimit).orElseThrow().getStatus()).isEqualTo(PaymentStatus.DECLINED);

        PaymentApi operator = new PaymentApi(as(http, "olga", "payments:operate"));
        String orderless = OrderlessPayments.create(jdbc);
        assertThat(operator.authorize(orderless, "key-1").getStatusCode().value()).isEqualTo(200);
        assertThat(operator.settle(orderless, "key-2").getStatusCode().value()).isEqualTo(200);
        assertThat(operator.refund(orderless, "key-3").getStatusCode().value()).isEqualTo(200);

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
                "DELETE FROM payments",
                "DELETE FROM provider_operations",
                "DELETE FROM idempotency_records",
                "DELETE FROM voided_orders",
                "UPDATE payments SET order_id = gen_random_uuid()",
                "UPDATE payments SET owner = 'mallory'",
                "UPDATE payments SET id = gen_random_uuid()",
                "UPDATE payments SET created_at = now()",
                "UPDATE payments SET amount = 0.01",
                "UPDATE payments SET currency = 'EUR'",
                "UPDATE payments SET merchant_reference = 'x'",
                "UPDATE payments SET status = 'SETTLED', amount = 0.01")) {
            assertThatThrownBy(() -> jdbc.execute(statement)).as(statement).isInstanceOf(DataAccessException.class)
                    .rootCause().hasMessageContaining("permission denied");
        }
    }
}
