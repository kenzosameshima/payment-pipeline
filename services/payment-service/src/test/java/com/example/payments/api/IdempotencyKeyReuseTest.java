package com.example.payments.api;

import com.example.payments.support.PaymentApi;
import com.example.payments.support.PostgresTestConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * An idempotency key names one request. Retrying that request returns its result; sending a different request
 * under the same key is a client mistake that must be refused, not answered with the result of the first one
 * (which would tell the client its second request succeeded when it was never run).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class IdempotencyKeyReuseTest {

    /** Sends every request with a token that may do everything; who may do what is in PaymentAccessTest. */
    private TestRestTemplate http;

    @Autowired
    private JdbcTemplate jdbc;

    private PaymentApi api;

    @Autowired
    void callAsSomebodyWhoMayDoEverything(TestRestTemplate anonymous) {
        http = as(anonymous, "olga", "payments:write", "payments:operate", "metrics:read");
    }

    @BeforeEach
    void setUp() {
        api = new PaymentApi(http);
    }

    @Test
    void retryingTheSameCreateReturnsTheSamePayment() {
        String key = key();
        String reference = "ORDER-" + UUID.randomUUID();

        ResponseEntity<String> first = api.create(key, reference);
        ResponseEntity<String> retry = api.create(key, reference);

        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(retry.getBody()).isEqualTo(first.getBody());
    }

    @Test
    void refusesACreateWithAKeyThatCreatedADifferentPayment() {
        String key = key();
        String firstReference = "ORDER-" + UUID.randomUUID();
        String otherReference = "ORDER-" + UUID.randomUUID();
        api.create(key, firstReference);

        ResponseEntity<String> other = api.create(key, otherReference);

        assertThat(other.getStatusCode().value()).isEqualTo(409);
        assertThat(other.getBody()).contains("IDEMPOTENCY_KEY_REUSED");
        assertThat(count("SELECT count(*) FROM payments WHERE merchant_reference = ?", otherReference))
                .as("the refused request created nothing").isZero();
    }

    @Test
    void refusesAnAuthorizeWithAKeyThatAuthorizedAnotherPayment() {
        String firstId = PaymentApi.paymentIdOf(api.create(key(), "ORDER-" + UUID.randomUUID()));
        String otherId = PaymentApi.paymentIdOf(api.create(key(), "ORDER-" + UUID.randomUUID()));
        String key = key();
        api.authorize(firstId, key);

        ResponseEntity<String> other = api.authorize(otherId, key);

        assertThat(other.getStatusCode().value()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?::uuid", String.class, otherId))
                .as("the payment the refused request named was not touched").isEqualTo("CREATED");
    }

    @Test
    void refusesASettleWithAKeyThatSettledAnotherPayment() {
        String firstId = authorized();
        String otherId = authorized();
        String key = key();
        api.settle(firstId, key);

        ResponseEntity<String> other = api.settle(otherId, key);

        assertThat(other.getStatusCode().value()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?::uuid", String.class, otherId))
                .isEqualTo("AUTHORIZED");
    }

    /** Unlike the references of an authorize or a settle, the reason is kept, so another reason is another request. */
    @Test
    void refusesARefundWithAKeyThatWasUsedForAnotherPaymentOrReason() {
        String firstId = settled();
        String otherId = settled();
        String key = key();
        ResponseEntity<String> first = api.refund(firstId, key, "Broken");

        assertThat(api.refund(firstId, key, "Broken").getBody()).as("a retry replays").isEqualTo(first.getBody());
        for (ResponseEntity<String> other : List.of(api.refund(otherId, key, "Broken"), api.refund(firstId, key, "Late"))) {
            assertThat(other.getStatusCode().value()).isEqualTo(409);
            assertThat(other.getBody()).contains("IDEMPOTENCY_KEY_REUSED");
        }
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?::uuid", String.class, otherId)).isEqualTo("SETTLED");
        assertThat(jdbc.queryForList("SELECT reason FROM payment_refund_requests WHERE payment_id = ?::uuid", String.class, firstId))
                .containsExactly("Broken");
    }

    /** Nobody can say whose such a key is, so it is neither replayed nor run again: this may be a late retry. */
    @Test
    void refusesAKeyRecordedBeforeKeysBelongedToACaller() {
        String key = key();
        String reference = "ORDER-" + UUID.randomUUID();
        String paymentId = PaymentApi.paymentIdOf(api.create(key, reference));
        jdbc.update("UPDATE idempotency_records SET caller = NULL, request_fingerprint = NULL WHERE idempotency_key = ?", key);

        ResponseEntity<String> retry = api.create(key, reference);

        assertThat(retry.getStatusCode().value()).isEqualTo(409);
        assertThat(retry.getBody()).contains("IDEMPOTENCY_KEY_REUSED").doesNotContain(paymentId);
        assertThat(count("SELECT count(*) FROM payments WHERE merchant_reference = ?", reference)).as("nothing new was created").isEqualTo(1);
    }

    private String authorized() {
        String id = PaymentApi.paymentIdOf(api.create(key(), "ORDER-" + UUID.randomUUID()));
        api.authorize(id, key());
        return id;
    }

    private String settled() {
        String id = authorized();
        api.settle(id, key());
        return id;
    }

    private int count(String sql, Object... args) {
        Integer count = jdbc.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }

    private static String key() {
        return "key-" + UUID.randomUUID();
    }
}
