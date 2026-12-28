package com.example.orders.api;

import com.example.httpsecurity.test.TestTokens;
import com.example.orders.OrderServiceApplication;
import com.example.orders.support.PostgresTestConfig;
import com.example.orders.support.Prices;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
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

/** Who may place, read and list orders, over real HTTP and against a real PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false"
})
@Import(PostgresTestConfig.class)
class OrderAccessTest {

    private static final String ORDER = """
            {"items":[{"sku":"WIDGET-1","quantity":2}],"amount":"125.5","currency":"USD"}""";
    private static final String LIST = "/api/v1/orders?status=AWAITING_PAYMENT&limit=200";

    @Autowired
    private TestRestTemplate anonymous;

    @Autowired
    private JdbcTemplate jdbc;

    private TestRestTemplate alice;
    private TestRestTemplate bob;
    private TestRestTemplate operator;

    @BeforeEach
    void setPrices() {
        Prices.set(jdbc, "WIDGET-1", "USD", "62.75");
    }

    @BeforeEach
    void callers() {
        alice = as(anonymous, "alice", "orders:write", "orders:read");
        bob = as(anonymous, "bob", "orders:write", "orders:read");
        operator = as(anonymous, "olga", "orders:operate");
    }

    // ---- scopes --------------------------------------------------------------------------------------------------

    @Test
    void nothingIsAnsweredWithoutAToken() {
        String id = idOf(place(alice, key()));

        assertThat(place(anonymous, key()).getStatusCode().value()).isEqualTo(401);
        assertThat(status(anonymous, "/api/v1/orders/" + id)).isEqualTo(401);
        assertThat(status(anonymous, LIST)).isEqualTo(401);
    }

    @Test
    void aTokenThatCannotBeTrustedIsRefused() {
        Date past = Date.from(Instant.now().minusSeconds(300));
        List<String> tokens = List.of(
                sign(claims("alice", "orders:write").build(), TestTokens.newKeyPair()),
                sign(claims("alice", "orders:write").expirationTime(past).build()),
                sign(claims("alice", "orders:write").issuer("https://elsewhere.test").build()),
                sign(claims("alice", "orders:write").audience("another-api").build()));

        for (String token : tokens) {
            assertThat(place(TestTokens.withToken(anonymous, token), key()).getStatusCode().value()).isEqualTo(401);
        }
    }

    @Test
    void eachOperationNeedsItsOwnScope() {
        String id = idOf(place(alice, key()));

        assertThat(place(as(anonymous, "alice", "orders:read"), key()).getStatusCode().value()).as("reading is not placing").isEqualTo(403);
        assertThat(place(operator, key()).getStatusCode().value()).as("operating is not placing").isEqualTo(403);
        assertThat(status(as(anonymous, "alice", "orders:write"), "/api/v1/orders/" + id)).as("placing is not reading").isEqualTo(403);
        assertThat(status(alice, LIST)).as("a list has everybody's orders").isEqualTo(403);
        assertThat(status(operator, LIST)).isEqualTo(200);
    }

    @Test
    void aRouteNobodyConfiguredIsDenied() {
        String id = idOf(place(alice, key()));

        assertThat(status(anonymous, "/actuator/info")).isEqualTo(401);
        assertThat(status(operator, "/actuator/info")).isEqualTo(403);
        assertThat(alice.exchange("/api/v1/orders/" + id, HttpMethod.DELETE, null, String.class).getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void healthIsPublic() {
        assertThat(status(anonymous, "/actuator/health/readiness")).isEqualTo(200);
    }

    @Test
    void refusalsAreProblemDetailsLikeTheServicesOtherErrors() {
        ResponseEntity<String> unauthenticated = anonymous.getForEntity(LIST, String.class);
        ResponseEntity<String> forbidden = alice.getForEntity(LIST, String.class);

        for (ResponseEntity<String> refusal : List.of(unauthenticated, forbidden)) {
            assertThat(refusal.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
            assertThat(JsonPath.<Integer>read(refusal.getBody(), "$.status")).isEqualTo(refusal.getStatusCode().value());
            assertThat(refusal.getBody()).doesNotContain("scope").doesNotContain("Exception");
        }
    }

    // ---- whose order it is ---------------------------------------------------------------------------------------

    @Test
    void somebodyElsesOrderLooksLikeOneThatDoesNotExist() {
        String id = idOf(place(alice, key()));
        String unknown = UUID.randomUUID().toString();

        ResponseEntity<String> asBob = bob.getForEntity("/api/v1/orders/" + id, String.class);
        ResponseEntity<String> missing = bob.getForEntity("/api/v1/orders/" + unknown, String.class);

        assertThat(status(alice, "/api/v1/orders/" + id)).isEqualTo(200);
        assertThat(asBob.getStatusCode().value()).isEqualTo(404);
        assertThat(asBob.getBody()).as("the same answer, to the letter").isEqualTo(missing.getBody().replace(unknown, id));
    }

    @Test
    void anOperatorReadsAnybodysOrder() {
        String id = idOf(place(alice, key()));

        assertThat(status(operator, "/api/v1/orders/" + id)).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(operator.getForEntity(LIST, String.class).getBody(), "$[*].id")).contains(id);
    }

    // ---- whose idempotency key it is -----------------------------------------------------------------------------

    @Test
    void twoCallersCanUseTheSameKeyAndEachGetsItsOwnOrder() {
        String key = key();

        ResponseEntity<String> forAlice = place(alice, key);
        ResponseEntity<String> forBob = place(bob, key);

        assertThat(forBob.getStatusCode().value()).isEqualTo(202);
        assertThat(idOf(forBob)).isNotEqualTo(idOf(forAlice));
        assertThat(place(alice, key).getBody()).as("a retry still gets the caller's own").isEqualTo(forAlice.getBody());
        assertThat(place(bob, key).getBody()).isEqualTo(forBob.getBody());
    }

    /** An order placed before orders had an owner: nobody can say whose it is, so only an operator sees it. */
    @Test
    void anOrderFromBeforeOwnersIsNobodysAndItsKeyIsRefused() {
        String key = key();
        String id = idOf(place(alice, key));
        jdbc.update("UPDATE orders SET owner = NULL WHERE id = ?::uuid", id);

        ResponseEntity<String> retry = place(alice, key);
        ResponseEntity<String> byAnother = place(bob, key);

        assertThat(retry.getStatusCode().value()).as("it might be a retry of that order, so it is not placed again").isEqualTo(409);
        assertThat(byAnother.getStatusCode().value()).isEqualTo(409);
        assertThat(byAnother.getBody()).doesNotContain(id);
        assertThat(status(alice, "/api/v1/orders/" + id)).isEqualTo(404);
        assertThat(status(operator, "/api/v1/orders/" + id)).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE idempotency_key = ?", Long.class, key)).isEqualTo(1L);
    }

    // ---- configuration -------------------------------------------------------------------------------------------

    /** Everything else it needs is there, so the key is what stops it. */
    @Test
    void theServiceDoesNotStartWithoutAKey() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(OrderServiceApplication.class, PostgresTestConfig.class)
                .run("--server.port=0", "--spring.security.oauth2.resourceserver.jwt.public-key-location="))
                .hasStackTraceContaining("There is no key to verify tokens with");
    }

    private static ResponseEntity<String> place(TestRestTemplate http, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        return http.postForEntity("/api/v1/orders", new HttpEntity<>(ORDER, headers), String.class);
    }

    private static String idOf(ResponseEntity<String> placed) {
        assertThat(placed.getStatusCode().value()).isEqualTo(202);
        return JsonPath.read(placed.getBody(), "$.id");
    }

    private static int status(TestRestTemplate http, String path) {
        return http.getForEntity(path, String.class).getStatusCode().value();
    }

    private static String key() {
        return "order-" + UUID.randomUUID();
    }
}
