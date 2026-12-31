package com.example.orders.api;

import com.example.orders.order.Order;
import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderStatus;
import com.example.orders.saga.OrderSaga;
import com.example.orders.support.Events;
import com.example.orders.support.PostgresTestConfig;
import com.example.orders.support.Prices;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;

/** What operators do over HTTP, against a real PostgreSQL: retry, resolve, refund, read what was done, and export. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false",
        "saga.max-retries=0"
})
@Import(PostgresTestConfig.class)
class OrderOperatorApiTest {

    @Autowired
    private TestRestTemplate anonymous;

    @Autowired
    private OrderSaga saga;

    @Autowired
    private OrderRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    private TestRestTemplate alice;
    private TestRestTemplate olga;

    @BeforeEach
    void setPrices() {
        Prices.set(jdbc, "WIDGET-1", "USD", "62.75");
    }

    @BeforeEach
    void callers() {
        alice = as(anonymous, "alice", "orders:write", "orders:read");
        olga = as(anonymous, "olga", "orders:operate");
    }

    // ---- retry ---------------------------------------------------------------------------------------------------

    @Test
    void anOperatorRetriesAnOrderAndTheRecordSaysWhoAndWhy() {
        UUID orderId = settlementUnanswered();

        ResponseEntity<String> retried = post(olga, orderId, "retry", "{\"note\":\"the provider is back\"}");

        assertThat(retried.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(retried.getBody(), "$.id")).isEqualTo(orderId.toString());
        assertThat(JsonPath.<String>read(retried.getBody(), "$.status")).isEqualTo("AWAITING_SETTLEMENT");
        List<Map<String, Object>> interventions = JsonPath.read(get(olga, orderId + "/interventions").getBody(), "$");
        assertThat(interventions).hasSize(1);
        assertThat(interventions.getFirst())
                .containsEntry("action", "RETRY").containsEntry("operator", "olga").containsEntry("note", "the provider is back")
                .containsEntry("statusBefore", "NEEDS_ATTENTION").containsEntry("statusAfter", "AWAITING_SETTLEMENT")
                .containsEntry("createdAt", JsonPath.read(retried.getBody(), "$.updatedAt"));
    }

    @Test
    void aRetryOfAnOrderThatDoesNotNeedOneIsRefusedAndNotRecorded() {
        UUID orderId = placed();

        ResponseEntity<String> refused = post(olga, orderId, "retry", "{\"note\":\"hurry up\"}");

        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody()).contains("AWAITING_PAYMENT");
        assertThat(get(olga, orderId + "/interventions").getBody()).isEqualTo("[]");
    }

    @Test
    void aRetryNeedsANoteThatFits() {
        UUID orderId = settlementUnanswered();

        for (String body : List.of("{}", "{\"note\":\"  \"}", "{\"note\":\"" + "n".repeat(501) + "\"}", "not json")) {
            assertThat(post(olga, orderId, "retry", body).getStatusCode().value()).as(body).isEqualTo(400);
        }
        assertThat(repository.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(post(olga, orderId, "retry", "{\"note\":\"" + "n".repeat(500) + "\"}").getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void anUnknownOrderIsNotFound() {
        assertThat(post(olga, UUID.randomUUID(), "retry", "{\"note\":\"n\"}").getStatusCode().value()).isEqualTo(404);
        assertThat(post(olga, UUID.randomUUID(), "resolve", resolution("CANCELLED")).getStatusCode().value()).isEqualTo(404);
        assertThat(post(olga, UUID.randomUUID(), "refund", "{\"note\":\"n\"}").getStatusCode().value()).isEqualTo(404);
        assertThat(get(olga, UUID.randomUUID() + "/interventions").getStatusCode().value()).isEqualTo(404);
    }

    // ---- resolve -------------------------------------------------------------------------------------------------

    @Test
    void anOperatorClosesAnOrderEitherWay() {
        // Cancelling has to undo the payment and the stock first, so the order is not closed yet.
        for (Map.Entry<String, String> expected : Map.of("CONFIRMED", "CONFIRMED", "CANCELLED", "CANCELLING").entrySet()) {
            UUID orderId = settlementUnanswered();
            String status = expected.getValue();

            ResponseEntity<String> resolved = post(olga, orderId, "resolve", resolution(expected.getKey()));

            assertThat(resolved.getStatusCode().value()).isEqualTo(200);
            assertThat(JsonPath.<String>read(resolved.getBody(), "$.status")).isEqualTo(status);
            String interventions = get(olga, orderId + "/interventions").getBody();
            assertThat(JsonPath.<List<String>>read(interventions, "$[*].action")).containsExactly("RESOLVE");
            assertThat(JsonPath.<List<String>>read(interventions, "$[*].statusAfter")).containsExactly(status);
            assertThat(post(olga, orderId, "resolve", resolution(expected.getKey())).getStatusCode().value()).as("once").isEqualTo(409);
        }
    }

    @Test
    void anOrderThatIsBeingUndoneIsNotConfirmedAndTheAnswerSaysWhy() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        saga.on(Events.stockReservationFailed(orderId, "Insufficient stock"));
        saga.on(Events.paymentVoidRejected(orderId, "The payment is already SETTLED and cannot be voided"));

        ResponseEntity<String> refused = post(olga, orderId, "resolve", resolution("CONFIRMED"));

        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(JsonPath.<String>read(refused.getBody(), "$.detail")).contains("being undone").contains("payment void");
    }

    @Test
    void anOrderWhoseMoneyWasTakenIsRefundedBeforeItIsClosed() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        saga.on(Events.stockReservationFailed(orderId, "Insufficient stock"));
        saga.on(Events.paymentVoidRejected(orderId, "The payment is already SETTLED and cannot be voided"));

        ResponseEntity<String> refused = post(olga, orderId, "resolve", resolution("CANCELLED"));

        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(JsonPath.<String>read(refused.getBody(), "$.detail")).contains("refund it");
        assertThat(post(olga, orderId, "refund", "{\"note\":\"charged by mistake\"}").getStatusCode().value()).isEqualTo(200);
        saga.on(Events.paymentRefundRejected(orderId, "SETTLED", "The provider refused"));
        ResponseEntity<String> closed = post(olga, orderId, "resolve", resolution("CANCELLED"));
        assertThat(closed.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(closed.getBody(), "$.status")).isEqualTo("CANCELLED");
    }

    @Test
    void aResolutionNeedsAFinalStatusAndANote() {
        UUID orderId = settlementUnanswered();

        for (String body : List.of(resolution("REJECTED"), resolution("confirmed"), "{\"status\":0,\"note\":\"n\"}", "{\"note\":\"n\"}",
                "{\"status\":\"CONFIRMED\"}", "{\"status\":\"CONFIRMED\",\"note\":\" \"}",
                "{\"status\":\"CONFIRMED\",\"note\":\"" + "n".repeat(501) + "\"}")) {
            assertThat(post(olga, orderId, "resolve", body).getStatusCode().value()).as(body).isEqualTo(400);
        }
        assertThat(repository.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
    }

    // ---- refund --------------------------------------------------------------------------------------------------

    @Test
    void anOperatorRefundsAConfirmedOrderOnce() {
        UUID orderId = confirmed();

        ResponseEntity<String> refunding = post(olga, orderId, "refund", "{\"note\":\"the customer sent it back\"}");

        assertThat(refunding.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(refunding.getBody(), "$.status")).isEqualTo("CANCELLING");
        assertThat(JsonPath.<String>read(refunding.getBody(), "$.failureReason")).isEqualTo("Refunded by an operator");
        List<Map<String, Object>> interventions = JsonPath.read(get(olga, orderId + "/interventions").getBody(), "$");
        assertThat(interventions).singleElement().satisfies(intervention -> assertThat(intervention)
                .containsEntry("action", "REFUND").containsEntry("operator", "olga").containsEntry("note", "the customer sent it back")
                .containsEntry("statusBefore", "CONFIRMED").containsEntry("statusAfter", "CANCELLING"));

        ResponseEntity<String> again = post(olga, orderId, "refund", "{\"note\":\"again\"}");
        assertThat(again.getStatusCode().value()).isEqualTo(409);
        assertThat(JsonPath.<String>read(again.getBody(), "$.detail")).contains("CANCELLING");
    }

    @Test
    void anOrderNotKnownToBePaidIsNotRefundedAndTheAnswerSaysWhy() {
        UUID orderId = settlementUnanswered();

        ResponseEntity<String> refused = post(olga, orderId, "refund", "{\"note\":\"to be safe\"}");

        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(JsonPath.<String>read(refused.getBody(), "$.detail")).contains("not known that the payment was taken");
        assertThat(get(olga, orderId + "/interventions").getBody()).isEqualTo("[]");
    }

    @Test
    void aRefundNeedsANoteThatFits() {
        UUID orderId = confirmed();

        for (String body : List.of("{}", "{\"note\":\"  \"}", "{\"note\":\"" + "n".repeat(501) + "\"}", "{\"note\":\"a\\u0000b\"}", "not json")) {
            assertThat(post(olga, orderId, "refund", body).getStatusCode().value()).as(body).isEqualTo(400);
        }
        assertThat(repository.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(post(olga, orderId, "refund", "{\"note\":\"" + "n".repeat(500) + "\"}").getStatusCode().value()).isEqualTo(200);
    }

    // ---- export --------------------------------------------------------------------------------------------------

    @Test
    void theExportShowsWhatAReconciliationNeeds() {
        // The history refuses this, so its triggers are off for a moment. Only a superuser can do that.
        jdbc.execute("SET session_replication_role = replica; TRUNCATE orders CASCADE; RESET session_replication_role");
        UUID unpaid = placed();
        UUID stuck = settlementUnanswered();

        ResponseEntity<String> export = get(olga, "export");

        assertThat(export.getStatusCode().value()).isEqualTo(200);
        Map<String, Map<String, Object>> byId = JsonPath.<List<Map<String, Object>>>read(export.getBody(), "$").stream()
                .collect(Collectors.toMap(row -> (String) row.get("id"), row -> row));
        assertThat(byId).containsOnlyKeys(unpaid.toString(), stuck.toString());
        assertThat(byId.get(unpaid.toString())).containsOnlyKeys("id", "status", "paymentId", "amount", "currency", "updatedAt")
                .containsEntry("status", "AWAITING_PAYMENT").containsEntry("paymentId", null)
                .containsEntry("amount", "125.5000").containsEntry("currency", "USD")
                .containsEntry("updatedAt", JsonPath.read(get(olga, unpaid.toString()).getBody(), "$.updatedAt"));
        assertThat(byId.get(stuck.toString())).containsEntry("status", "NEEDS_ATTENTION")
                .containsEntry("paymentId", repository.findById(stuck).orElseThrow().paymentId().toString());
    }

    @Test
    void theExportIsPagedByIdUntilAnEmptyPage() {
        // The history refuses this, so its triggers are off for a moment. Only a superuser can do that.
        jdbc.execute("SET session_replication_role = replica; TRUNCATE orders CASCADE; RESET session_replication_role");
        // Ids on both sides of the sign bit: PostgreSQL orders them as text does, not as Java's UUID.compareTo.
        List<String> ids = List.of("00000000-0000-4000-8000-000000000001", "7fffffff-0000-4000-8000-000000000001",
                "80000000-0000-4000-8000-000000000001", "80000000-0000-4000-8000-000000000002", "ffffffff-0000-4000-8000-000000000001");
        for (String id : ids.reversed()) {
            jdbc.update("""
                    INSERT INTO orders (id, owner, idempotency_key, request_fingerprint, amount, currency, status, created_at, updated_at)
                    VALUES (?::uuid, 'alice', ?, 'f', 10, 'USD', 'CONFIRMED', now(), now())""", id, id);
        }

        assertThat(exportedIds("export?limit=2")).isEqualTo(ids.subList(0, 2));
        assertThat(exportedIds("export?limit=2&after=" + ids.get(1))).isEqualTo(ids.subList(2, 4));
        assertThat(exportedIds("export?limit=2&after=" + ids.get(3))).isEqualTo(ids.subList(4, 5));
        assertThat(get(olga, "export?limit=2&after=" + ids.get(4)).getBody()).isEqualTo("[]");
        assertThat(exportedIds("export?after=10000000-0000-4000-8000-000000000001")).as("an id that is not an order's").isEqualTo(ids.subList(1, 5));
    }

    @Test
    void theExportRefusesAnAbsurdPage() {
        for (String query : List.of("limit=0", "limit=501", "limit=many", "after=not-an-id")) {
            assertThat(get(olga, "export?" + query).getStatusCode().value()).as(query).isEqualTo(400);
        }
        assertThat(get(olga, "export?limit=500").getStatusCode().value()).isEqualTo(200);
    }

    /** {@code /export} also looks like {@code /{id}}, which orders:read may call. */
    @Test
    void onlyOperatorsMayExport() {
        assertThat(get(anonymous, "export").getStatusCode().value()).isEqualTo(401);
        assertThat(get(alice, "export").getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void theReconciliationMayExportAndNothingElse() {
        TestRestTemplate reconciliation = as(anonymous, "reconciliation", "reconciliation:read");

        assertThat(get(reconciliation, "export").getStatusCode().value()).isEqualTo(200);
        assertThat(get(reconciliation, UUID.randomUUID().toString()).getStatusCode().value()).isEqualTo(403);
    }

    // ---- access --------------------------------------------------------------------------------------------------

    @Test
    void onlyOperatorsMayInterveneAndReadInterventions() {
        UUID orderId = settlementUnanswered();
        UUID paid = confirmed();

        for (Map.Entry<TestRestTemplate, Integer> caller : Map.of(anonymous, 401, alice, 403).entrySet()) {
            assertThat(post(caller.getKey(), orderId, "retry", "{\"note\":\"mine\"}").getStatusCode().value()).isEqualTo(caller.getValue());
            assertThat(post(caller.getKey(), orderId, "resolve", resolution("CONFIRMED")).getStatusCode().value()).isEqualTo(caller.getValue());
            assertThat(post(caller.getKey(), paid, "refund", "{\"note\":\"mine\"}").getStatusCode().value()).isEqualTo(caller.getValue());
            assertThat(get(caller.getKey(), orderId + "/interventions").getStatusCode().value()).isEqualTo(caller.getValue());
        }
        assertThat(repository.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(repository.findById(paid).orElseThrow().status()).isEqualTo(OrderStatus.CONFIRMED);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private UUID placed() {
        HttpHeaders headers = json();
        headers.set("Idempotency-Key", "order-" + UUID.randomUUID());
        String body = """
                {"items":[{"sku":"WIDGET-1","quantity":2}],"amount":"125.5","currency":"USD"}""";
        ResponseEntity<String> placed = alice.postForEntity("/api/v1/orders", new HttpEntity<>(body, headers), String.class);
        return UUID.fromString(JsonPath.read(placed.getBody(), "$.id"));
    }

    private UUID confirmed() {
        UUID orderId = placed();
        UUID paymentId = UUID.randomUUID();
        saga.on(Events.paymentAuthorized(orderId, paymentId));
        saga.on(Events.stockReserved(orderId));
        saga.on(Events.paymentSettled(orderId, paymentId));
        assertThat(repository.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.CONFIRMED);
        return orderId;
    }

    /** An order nobody knows whether it was paid: the settlement was not answered, and there are no retries here. */
    private UUID settlementUnanswered() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        saga.on(Events.stockReserved(orderId));
        jdbc.update("UPDATE orders SET deadline_at = ? WHERE id = ?", OffsetDateTime.now().minusSeconds(5), orderId);
        saga.expireOverdue();
        Order stuck = repository.findById(orderId).orElseThrow();
        assertThat(stuck.status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        return orderId;
    }

    private static String resolution(String status) {
        return "{\"status\":\"" + status + "\",\"note\":\"checked with the provider\"}";
    }

    private static ResponseEntity<String> post(TestRestTemplate http, UUID orderId, String action, String body) {
        return http.postForEntity("/api/v1/orders/" + orderId + "/" + action, new HttpEntity<>(body, json()), String.class);
    }

    private static ResponseEntity<String> get(TestRestTemplate http, String path) {
        return http.getForEntity("/api/v1/orders/" + path, String.class);
    }

    private List<String> exportedIds(String path) {
        return JsonPath.read(get(olga, path).getBody(), "$[*].id");
    }

    private static HttpHeaders json() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
