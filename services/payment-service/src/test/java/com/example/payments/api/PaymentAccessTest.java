package com.example.payments.api;

import com.example.httpsecurity.test.TestTokens;
import com.example.payments.PaymentProcessingApiApplication;
import com.example.payments.commands.PaymentCommandHandler;
import com.example.payments.support.Commands;
import com.example.payments.support.OrderlessPayments;
import com.example.payments.support.PaymentApi;
import com.example.payments.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static com.example.httpsecurity.test.TestTokens.claims;
import static com.example.httpsecurity.test.TestTokens.sign;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Who may move payments, over real HTTP and against a real PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@AutoConfigureObservability
@Import(PostgresTestConfig.class)
class PaymentAccessTest {

    @Autowired
    private TestRestTemplate anonymous;

    @Autowired
    private PaymentCommandHandler commands;

    @Autowired
    private JdbcTemplate jdbc;

    private PaymentApi operator;
    private PaymentApi colleague;

    @BeforeEach
    void callers() {
        operator = new PaymentApi(as(anonymous, "olga", "payments:operate"));
        colleague = new PaymentApi(as(anonymous, "otto", "payments:operate"));
    }

    // ---- scopes --------------------------------------------------------------------------------------------------

    @Test
    void nothingIsAnsweredWithoutAToken() {
        String id = OrderlessPayments.create(jdbc);
        PaymentApi nobody = new PaymentApi(anonymous);

        assertThat(status(nobody.authorize(id, key()))).isEqualTo(401);
        assertThat(status(nobody.settle(id, key()))).isEqualTo(401);
        assertThat(status(nobody.refund(id, key()))).isEqualTo(401);
    }

    @Test
    void aTokenThatCannotBeTrustedIsRefused() {
        Date past = Date.from(Instant.now().minusSeconds(300));
        List<String> tokens = List.of(
                sign(claims("olga", "payments:operate").build(), TestTokens.newKeyPair()),
                sign(claims("olga", "payments:operate").expirationTime(past).build()),
                sign(claims("olga", "payments:operate").issuer("https://elsewhere.test").build()),
                sign(claims("olga", "payments:operate").audience("another-api").build()));

        String id = OrderlessPayments.create(jdbc);
        for (String token : tokens) {
            assertThat(status(new PaymentApi(TestTokens.withToken(anonymous, token)).authorize(id, key()))).isEqualTo(401);
        }
    }

    /** Only the order saga makes payments, with the amount the order service worked out. No token lets a caller choose one. */
    @Test
    void nobodyMakesAPaymentOverHttp() {
        String reference = "ORDER-" + UUID.randomUUID();
        HttpHeaders headers = new HttpHeaders();
        headers.set("Idempotency-Key", key());
        var request = new HttpEntity<>(Map.of("merchantReference", reference, "amount", "0.01", "currency", "USD"), headers);
        TestRestTemplate everything = as(anonymous, "olga", "payments:write", "payments:operate", "orders:write", "orders:operate", "metrics:read");

        assertThat(status(anonymous.postForEntity("/api/v1/payments", request, String.class))).isEqualTo(401);
        assertThat(status(everything.postForEntity("/api/v1/payments", request, String.class))).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE merchant_reference = ?", Integer.class, reference)).isZero();
    }

    /** Not even whoever made the payment, with the scope that used to be enough. */
    @Test
    void onlyOperatorsMoveAPayment() {
        String id = OrderlessPayments.create(jdbc);
        PaymentApi maker = new PaymentApi(as(anonymous, OrderlessPayments.MADE_BY, "payments:write", "orders:write", "reconciliation:read"));

        assertThat(status(maker.authorize(id, key()))).isEqualTo(403);
        assertThat(status(operator.authorize(id, key()))).isEqualTo(200);
        assertThat(status(maker.settle(id, key()))).isEqualTo(403);
        assertThat(status(operator.settle(id, key()))).isEqualTo(200);
        assertThat(status(maker.refund(id, key()))).isEqualTo(403);
        assertThat(statusOf(id)).isEqualTo("SETTLED");
        assertThat(status(operator.refund(id, key()))).isEqualTo(200);
    }

    @Test
    void aRouteNobodyConfiguredIsDenied() {
        TestRestTemplate everything = as(anonymous, "olga", "payments:operate", "metrics:read");

        assertThat(status(anonymous.getForEntity("/actuator/info", String.class))).isEqualTo(401);
        assertThat(status(everything.getForEntity("/actuator/info", String.class))).isEqualTo(403);
        assertThat(status(everything.getForEntity("/api/v1/payments", String.class))).isEqualTo(403);
    }

    @Test
    void healthIsPublicAndMetricsNeedTheirScope() {
        assertThat(status(anonymous.getForEntity("/actuator/health/readiness", String.class))).isEqualTo(200);
        assertThat(status(anonymous.getForEntity("/actuator/prometheus", String.class))).isEqualTo(401);
        assertThat(status(as(anonymous, "prometheus", "metrics:read").getForEntity("/actuator/prometheus", String.class))).isEqualTo(200);
    }

    @Test
    void refusalsUseTheServicesErrorFormat() {
        String id = OrderlessPayments.create(jdbc);

        for (ResponseEntity<String> refusal : List.of(new PaymentApi(anonymous).settle(id, key()),
                new PaymentApi(as(anonymous, "alice", "orders:write")).settle(id, key()))) {
            assertThat(JsonPath.<Integer>read(refusal.getBody(), "$.status")).isEqualTo(status(refusal));
            assertThat(JsonPath.<String>read(refusal.getBody(), "$.errorCode")).isEqualTo("REQUEST_REJECTED");
            assertThat(refusal.getBody()).doesNotContain("scope").doesNotContain("Exception");
        }
    }

    @Test
    void anOrdersPaymentIsRefusedEvenToAnOperator() {
        UUID orderId = UUID.randomUUID();
        commands.handle(Commands.authorize(orderId, "500", "USD"));
        String id = jdbc.queryForObject("SELECT id::text FROM payments WHERE order_id = ?", String.class, orderId);

        assertThat(status(operator.authorize(id, key()))).isEqualTo(409);
    }

    // ---- whose idempotency key it is -----------------------------------------------------------------------------

    @Test
    void twoCallersCanUseTheSameKeyAndEachGetsItsOwnResult() {
        String key = key();
        String first = OrderlessPayments.create(jdbc);
        String second = OrderlessPayments.create(jdbc);

        ResponseEntity<String> forOlga = operator.authorize(first, key);
        ResponseEntity<String> forOtto = colleague.authorize(second, key);

        assertThat(status(forOtto)).isEqualTo(200);
        assertThat(forOlga.getBody()).contains(first);
        assertThat(forOtto.getBody()).contains(second);
        assertThat(operator.authorize(first, key).getBody()).as("a retry still gets the caller's own").isEqualTo(forOlga.getBody());
        assertThat(colleague.authorize(second, key).getBody()).isEqualTo(forOtto.getBody());
    }

    // ---- configuration -------------------------------------------------------------------------------------------

    /** Everything else it needs is there, so the key is what stops it. */
    @Test
    void theServiceDoesNotStartWithoutAKey() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(PaymentProcessingApiApplication.class, PostgresTestConfig.class)
                .run("--server.port=0", "--spring.security.oauth2.resourceserver.jwt.public-key-location="))
                .hasStackTraceContaining("There is no key to verify tokens with");
    }

    private String statusOf(String paymentId) {
        return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?::uuid", String.class, paymentId);
    }

    private static int status(ResponseEntity<String> response) {
        return response.getStatusCode().value();
    }

    private static String key() {
        return "key-" + UUID.randomUUID();
    }
}
