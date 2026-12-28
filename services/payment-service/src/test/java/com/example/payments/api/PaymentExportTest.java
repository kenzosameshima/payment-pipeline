package com.example.payments.api;

import com.example.payments.commands.PaymentCommandHandler;
import com.example.payments.support.Commands;
import com.example.payments.support.PaymentApi;
import com.example.payments.support.PostgresTestConfig;
import com.example.provider.Fault;
import com.example.provider.ProviderSimulator;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;

/** The export that reconciliation reads, over real HTTP and against a real PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false",
        // The tests say when the provider is asked.
        "payments.provider.worker.poll-interval=1h"})
@Import(PostgresTestConfig.class)
class PaymentExportTest {

    private static final String EXPORT = "/api/v1/payments/export";

    @Autowired
    private TestRestTemplate anonymous;

    @Autowired
    private PaymentCommandHandler commands;

    @Autowired
    private ProviderSimulator provider;

    @Autowired
    private JdbcTemplate jdbc;

    private TestRestTemplate operator;
    private PaymentApi payments;

    @BeforeEach
    void emptyDatabase() {
        // The history refuses this, so its triggers are off for a moment. Only a superuser can do that.
        jdbc.execute("SET session_replication_role = replica; TRUNCATE payments CASCADE; RESET session_replication_role");
        operator = as(anonymous, "olga", "payments:operate");
        payments = new PaymentApi(as(anonymous, "alice", "payments:write", "payments:operate"));
    }

    @Test
    void needsTheScopeToOperatePayments() {
        assertThat(status(anonymous, EXPORT)).isEqualTo(401);
        assertThat(status(as(anonymous, "alice", "payments:write", "orders:operate"), EXPORT)).isEqualTo(403);
        assertThat(status(operator, EXPORT)).isEqualTo(200);
        assertThat(status(as(anonymous, "reconciliation", "reconciliation:read"), EXPORT)).isEqualTo(200);
    }

    @Test
    void showsAPaymentMadeOverHttp() {
        String id = PaymentApi.paymentIdOf(payments.create("key-1", "ORDER-1", "125.5", "USD"));

        Map<String, Object> payment = page("").getFirst();

        assertThat(payment).containsOnlyKeys("id", "orderId", "status", "amount", "currency", "updatedAt")
                .containsEntry("id", id)
                .containsEntry("orderId", null)
                .containsEntry("status", "CREATED")
                .containsEntry("amount", "125.5000")
                .containsEntry("currency", "USD");
        assertThat(OffsetDateTime.parse((String) payment.get("updatedAt")))
                .isEqualTo(jdbc.queryForObject("SELECT updated_at FROM payments", OffsetDateTime.class));
    }

    @Test
    void showsARefundedPaymentWithTheSameFields() {
        String id = PaymentApi.paymentIdOf(payments.create("key-5", "ORDER-1", "125.5", "USD"));
        payments.authorize(id, "key-6");
        payments.settle(id, "key-7");
        payments.refund(id, "key-8");

        assertThat(page("").getFirst()).containsOnlyKeys("id", "orderId", "status", "amount", "currency", "updatedAt")
                .containsEntry("id", id)
                .containsEntry("status", "REFUNDED")
                .containsEntry("amount", "125.5000");
    }

    @Test
    void showsTheOrderAPaymentWasMadeFor() {
        UUID orderId = UUID.randomUUID();
        commands.handle(Commands.authorize(orderId, "10", "USD"));

        assertThat(page("").getFirst()).containsEntry("orderId", orderId.toString());
    }

    @Test
    void pagesThroughAllPaymentsOrderedById() {
        for (int i = 0; i < 5; i++) {
            commands.handle(Commands.authorize(UUID.randomUUID(), "10", "USD"));
        }
        List<String> expected = jdbc.queryForList("SELECT id::text FROM payments ORDER BY id", String.class);

        List<String> read = new ArrayList<>();
        List<Map<String, Object>> page = page("?limit=2");
        while (!page.isEmpty()) {
            assertThat(page).hasSizeLessThanOrEqualTo(2);
            page.forEach(payment -> read.add((String) payment.get("id")));
            page = page("?limit=2&after=" + read.getLast());
        }

        assertThat(read).isEqualTo(expected);
        assertThat(page("")).as("without a limit").hasSize(5);
    }

    @Test
    void refusesParametersThatAreNotValid() {
        for (String query : List.of("?limit=0", "?limit=-1", "?limit=501", "?limit=many", "?after=not-an-id")) {
            assertThat(status(operator, EXPORT + query)).as(query).isEqualTo(400);
        }
        assertThat(status(operator, EXPORT + "?limit=500")).isEqualTo(200);
    }

    /**
     * The provider may have taken the money while the payment's row still looks as it did an hour ago. The export has to
     * show that something is going on, or a reader takes the difference for an error.
     */
    @Test
    void aPaymentTheProviderIsBeingAskedAboutCountsAsJustChanged() {
        String id = PaymentApi.paymentIdOf(payments.create("key-2", "ORDER-1", "10", "USD"));
        payments.authorize(id, "key-3");
        jdbc.update("UPDATE payments SET updated_at = now() - interval '1 hour'");
        jdbc.update("UPDATE provider_operations SET updated_at = now() - interval '1 hour'");
        OffsetDateTime before = OffsetDateTime.now().minusMinutes(1);
        assertThat(updatedAt()).isBefore(before);

        provider.failNext(Fault.LOSE_RESPONSE);
        payments.settle(id, "key-4");

        assertThat(page("").getFirst()).containsEntry("status", "AUTHORIZED");
        assertThat(updatedAt()).isAfter(before);
    }

    private OffsetDateTime updatedAt() {
        return OffsetDateTime.parse((String) page("").getFirst().get("updatedAt"));
    }

    private List<Map<String, Object>> page(String query) {
        ResponseEntity<String> response = operator.getForEntity(EXPORT + query, String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return JsonPath.read(response.getBody(), "$");
    }

    private static int status(TestRestTemplate http, String path) {
        return http.getForEntity(path, String.class).getStatusCode().value();
    }
}
