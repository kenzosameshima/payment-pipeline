package com.example.payments.api;

import com.example.httpsecurity.test.TestTokens;
import com.example.payments.PaymentProcessingApiApplication;
import com.example.payments.commands.PaymentCommandHandler;
import com.example.payments.support.Commands;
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
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static com.example.httpsecurity.test.TestTokens.claims;
import static com.example.httpsecurity.test.TestTokens.sign;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Who may make and move payments, over real HTTP and against a real PostgreSQL. */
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

    private PaymentApi alice;
    private PaymentApi bob;
    private PaymentApi operator;

    @BeforeEach
    void callers() {
        alice = new PaymentApi(as(anonymous, "alice", "payments:write"));
        bob = new PaymentApi(as(anonymous, "bob", "payments:write"));
        operator = new PaymentApi(as(anonymous, "olga", "payments:operate"));
    }

    // ---- scopes --------------------------------------------------------------------------------------------------

    @Test
    void nothingIsAnsweredWithoutAToken() {
        String id = create(alice);
        PaymentApi nobody = new PaymentApi(anonymous);

        assertThat(status(nobody.create(key(), "ORDER-1"))).isEqualTo(401);
        assertThat(status(nobody.authorize(id, key()))).isEqualTo(401);
        assertThat(status(nobody.settle(id, key()))).isEqualTo(401);
        assertThat(status(nobody.refund(id, key()))).isEqualTo(401);
    }

    @Test
    void aTokenThatCannotBeTrustedIsRefused() {
        Date past = Date.from(Instant.now().minusSeconds(300));
        List<String> tokens = List.of(
                sign(claims("alice", "payments:write").build(), TestTokens.newKeyPair()),
                sign(claims("alice", "payments:write").expirationTime(past).build()),
                sign(claims("alice", "payments:write").issuer("https://elsewhere.test").build()),
                sign(claims("alice", "payments:write").audience("another-api").build()));

        for (String token : tokens) {
            assertThat(status(new PaymentApi(TestTokens.withToken(anonymous, token)).create(key(), "ORDER-1"))).isEqualTo(401);
        }
    }

    @Test
    void eachOperationNeedsItsOwnScope() {
        String id = create(alice);
        PaymentApi reader = new PaymentApi(as(anonymous, "alice", "orders:write"));

        assertThat(status(reader.create(key(), "ORDER-1"))).isEqualTo(403);
        assertThat(status(reader.authorize(id, key()))).isEqualTo(403);
        assertThat(status(operator.create(key(), "ORDER-1"))).as("operating is not creating").isEqualTo(403);
        assertThat(status(alice.authorize(id, key()))).isEqualTo(200);
        assertThat(status(alice.settle(id, key()))).as("not even its creator settles it").isEqualTo(403);
        assertThat(status(operator.settle(id, key()))).isEqualTo(200);
        assertThat(status(alice.refund(id, key()))).as("nor refunds it").isEqualTo(403);
        assertThat(status(new PaymentApi(as(anonymous, "reconciliation", "reconciliation:read")).refund(id, key()))).isEqualTo(403);
        assertThat(statusOf(id)).isEqualTo("SETTLED");
        assertThat(status(operator.refund(id, key()))).isEqualTo(200);
    }

    @Test
    void aRouteNobodyConfiguredIsDenied() {
        TestRestTemplate everything = as(anonymous, "olga", "payments:write", "payments:operate", "metrics:read");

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
        String id = create(alice);

        for (ResponseEntity<String> refusal : List.of(new PaymentApi(anonymous).settle(id, key()), alice.settle(id, key()))) {
            assertThat(JsonPath.<Integer>read(refusal.getBody(), "$.status")).isEqualTo(status(refusal));
            assertThat(JsonPath.<String>read(refusal.getBody(), "$.errorCode")).isEqualTo("REQUEST_REJECTED");
            assertThat(refusal.getBody()).doesNotContain("scope").doesNotContain("Exception");
        }
    }

    // ---- whose payment it is -------------------------------------------------------------------------------------

    @Test
    void somebodyElsesPaymentLooksLikeOneThatDoesNotExist() {
        String id = create(alice);
        String unknown = UUID.randomUUID().toString();

        ResponseEntity<String> byBob = bob.authorize(id, key());
        ResponseEntity<String> missing = bob.authorize(unknown, key());

        assertThat(status(byBob)).isEqualTo(404);
        for (String field : List.of("$.status", "$.errorCode", "$.message", "$.details")) {
            assertThat(JsonPath.<Object>read(byBob.getBody(), field)).hasToString(
                    JsonPath.<Object>read(missing.getBody(), field).toString().replace(unknown, id));
        }
        assertThat(statusOf(id)).as("it was not touched").isEqualTo("CREATED");
    }

    @Test
    void anOperatorActsOnAnybodysPayment() {
        String id = create(alice);

        assertThat(status(operator.authorize(id, key()))).isEqualTo(200);
        assertThat(status(operator.settle(id, key()))).isEqualTo(200);
    }

    @Test
    void anOrdersPaymentIsNobodysOverHttp() {
        UUID orderId = UUID.randomUUID();
        commands.handle(Commands.authorize(orderId, "500", "USD"));
        String id = jdbc.queryForObject("SELECT id::text FROM payments WHERE order_id = ?", String.class, orderId);

        assertThat(status(alice.authorize(id, key()))).as("she is not told that it exists").isEqualTo(404);
        assertThat(status(operator.authorize(id, key()))).isEqualTo(409);
    }

    @Test
    void aPaymentFromBeforeOwnersIsLeftToOperators() {
        String id = create(alice);
        jdbc.update("UPDATE payments SET owner = NULL WHERE id = ?::uuid", id);

        assertThat(status(alice.authorize(id, key()))).isEqualTo(404);
        assertThat(status(operator.authorize(id, key()))).isEqualTo(200);
    }

    // ---- whose idempotency key it is -----------------------------------------------------------------------------

    @Test
    void twoCallersCanUseTheSameKeyAndEachGetsItsOwnPayment() {
        String key = key();

        ResponseEntity<String> forAlice = alice.create(key, "ORDER-1");
        ResponseEntity<String> forBob = bob.create(key, "ORDER-1");

        assertThat(status(forBob)).isEqualTo(201);
        assertThat(PaymentApi.paymentIdOf(forBob)).isNotEqualTo(PaymentApi.paymentIdOf(forAlice));
        assertThat(alice.create(key, "ORDER-1").getBody()).as("a retry still gets the caller's own").isEqualTo(forAlice.getBody());
        assertThat(bob.create(key, "ORDER-1").getBody()).isEqualTo(forBob.getBody());
    }

    @Test
    void repeatingAnothersAuthorizationWithItsKeyDoesNotShowItsResult() {
        String id = create(alice);
        String key = key();
        alice.authorize(id, key);

        assertThat(status(bob.authorize(id, key))).isEqualTo(404);
        assertThat(status(alice.authorize(id, key))).as("its own retry replays").isEqualTo(200);
    }

    // ---- configuration -------------------------------------------------------------------------------------------

    /** Everything else it needs is there, so the key is what stops it. */
    @Test
    void theServiceDoesNotStartWithoutAKey() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(PaymentProcessingApiApplication.class, PostgresTestConfig.class)
                .run("--server.port=0", "--spring.security.oauth2.resourceserver.jwt.public-key-location="))
                .hasStackTraceContaining("There is no key to verify tokens with");
    }

    private static String create(PaymentApi caller) {
        ResponseEntity<String> created = caller.create(key(), "ORDER-1");
        assertThat(status(created)).isEqualTo(201);
        return PaymentApi.paymentIdOf(created);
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
