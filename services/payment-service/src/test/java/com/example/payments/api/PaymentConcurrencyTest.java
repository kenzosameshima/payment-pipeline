package com.example.payments.api;

import com.example.payments.support.OrderlessPayments;
import com.example.payments.support.PostgresTestConfig;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fires real HTTP requests in parallel against a real PostgreSQL to verify the guarantees
 * the README makes: one business execution per (operation, idempotency key), and no 5xx
 * under contention.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@AutoConfigureObservability
@Import(PostgresTestConfig.class)
class PaymentConcurrencyTest {

    private static final int PARALLEL_REQUESTS = 50;

    /** Sends every request with a token that may do everything; who may do what is in PaymentAccessTest. */
    private TestRestTemplate http;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    void callAsSomebodyWhoMayDoEverything(TestRestTemplate anonymous) {
        http = as(anonymous, "olga", "payments:operate", "metrics:read");
    }

    @Test
    void parallelAuthorizeWithSameKeyExecutesOnceAndReplaysTheResult() throws Exception {
        String paymentId = OrderlessPayments.create(jdbc);
        String key = "authorize-" + UUID.randomUUID();
        double executedBefore = outcome("AUTHORIZE_PAYMENT", "executed");
        double replayedBefore = outcome("AUTHORIZE_PAYMENT", "replayed");

        List<ResponseEntity<String>> responses = runInParallel(() -> authorize(paymentId, key));

        assertThat(outcome("AUTHORIZE_PAYMENT", "executed") - executedBefore)
                .as("metrics: one execution").isEqualTo(1.0);
        assertThat(outcome("AUTHORIZE_PAYMENT", "replayed") - replayedBefore)
                .as("metrics: every other request is a replay").isEqualTo(PARALLEL_REQUESTS - 1.0);
        assertThat(responses).extracting(r -> r.getStatusCode().value())
                .as("every duplicate gets the original result, none fails").containsOnly(200);
        assertThat(responses.stream().map(ResponseEntity::getBody).collect(Collectors.toSet()))
                .as("all callers see the single authorization, byte for byte")
                .hasSize(1);
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?::uuid", String.class, paymentId))
                .isEqualTo("AUTHORIZED");
        assertThat(count("SELECT count(*) FROM provider_operations WHERE payment_id = ?::uuid", paymentId))
                .as("the provider was asked for it once").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM idempotency_records WHERE idempotency_key = ? AND status = 'COMPLETED'", key))
                .isEqualTo(1);
    }

    @Test
    void parallelAuthorizeWithDifferentKeysLetsExactlyOneWin() throws Exception {
        String paymentId = OrderlessPayments.create(jdbc);

        List<ResponseEntity<String>> responses = runInParallel(
                () -> authorize(paymentId, "authorize-" + UUID.randomUUID()));

        List<Integer> statuses = responses.stream().map(r -> r.getStatusCode().value()).toList();
        assertThat(statuses).as("no server errors under contention")
                .allMatch(s -> s == 200 || s == 409 || s == 422);
        assertThat(statuses.stream().filter(s -> s == 200).count())
                .as("exactly one caller performs the transition")
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?::uuid", String.class, paymentId))
                .isEqualTo("AUTHORIZED");
    }

    @Test
    void failedOperationDoesNotConsumeItsIdempotencyKey() {
        String key = "authorize-missing-" + UUID.randomUUID();

        ResponseEntity<String> response = authorize(UUID.randomUUID().toString(), key);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(count("SELECT count(*) FROM idempotency_records WHERE idempotency_key = ?", key))
                .as("the PROCESSING marker is rolled back together with the failed operation")
                .isZero();
    }

    @Test
    void exposesBusinessAndHttpMetricsForPrometheus() {
        authorize(OrderlessPayments.create(jdbc), "authorize-" + UUID.randomUUID());

        ResponseEntity<String> scrape = http.getForEntity("/actuator/prometheus", String.class);

        assertThat(scrape.getStatusCode().value()).isEqualTo(200);
        assertThat(scrape.getBody())
                .contains("payments_idempotency_total{application=\"payment-service\",operation=\"AUTHORIZE_PAYMENT\",outcome=\"executed\"")
                .contains("payments_transitions_total{application=\"payment-service\",status=\"AUTHORIZED\"")
                .contains("http_server_requests_seconds_bucket");
    }

    @Test
    void reportsLivenessAndReadinessProbes() {
        assertThat(http.getForEntity("/actuator/health/liveness", String.class).getStatusCode().value()).isEqualTo(200);
        assertThat(http.getForEntity("/actuator/health/readiness", String.class).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void replayReturnsTheOriginalResponseByteForByte() {
        String paymentId = OrderlessPayments.create(jdbc);
        String key = "authorize-" + UUID.randomUUID();

        ResponseEntity<String> original = authorize(paymentId, key);
        ResponseEntity<String> replay = authorize(paymentId, key);

        assertThat(original.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody())
                .as("raw text, not parsed JSON: 125.5 and 125.5000 parse to the same number")
                .isEqualTo(original.getBody());
    }

    private double outcome(String operation, String outcome) {
        return meters.counter("payments.idempotency", "operation", operation, "outcome", outcome).count();
    }

    private ResponseEntity<String> authorize(String paymentId, String idempotencyKey) {
        return post("/api/v1/payments/" + paymentId + "/authorize", idempotencyKey,
                Map.of("authorizationCode", "AUTH-001"));
    }

    private ResponseEntity<String> post(String path, String idempotencyKey, Map<String, String> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        return http.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    /** Releases all callers at the same instant to maximise contention. */
    private List<ResponseEntity<String>> runInParallel(Callable<ResponseEntity<String>> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_REQUESTS);
        try {
            CountDownLatch ready = new CountDownLatch(PARALLEL_REQUESTS);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < PARALLEL_REQUESTS; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return call.call();
                }));
            }
            ready.await();
            go.countDown();

            List<ResponseEntity<String>> responses = new ArrayList<>();
            for (Future<ResponseEntity<String>> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }
}
