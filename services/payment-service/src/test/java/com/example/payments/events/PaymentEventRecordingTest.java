package com.example.payments.events;

import com.example.payments.domain.Payment;
import com.example.payments.support.PaymentApi;
import com.example.payments.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;

import static com.example.httpsecurity.test.TestTokens.as;
import static com.example.payments.support.PaymentApi.paymentIdOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What lands in the outbox, and when. The relay is switched off so rows stay unpublished and
 * can be inspected.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class PaymentEventRecordingTest {

    /** Sends every request with a token that may do everything; who may do what is in PaymentAccessTest. */
    private TestRestTemplate http;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PaymentEvents events;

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
    void creatingAPaymentRecordsOnePaymentCreatedEvent() {
        String paymentId = paymentIdOf(api.create(key("create"), ref()));

        List<Map<String, Object>> events = eventsOf(paymentId);

        assertThat(events).hasSize(1);
        Map<String, Object> event = events.get(0);
        assertThat(event.get("event_type")).isEqualTo("PaymentCreated");
        assertThat(event.get("published_at")).as("not forwarded yet").isNull();

        String payload = (String) event.get("payload");
        assertThat((String) JsonPath.read(payload, "$.eventId")).isEqualTo(event.get("event_id").toString());
        assertThat((String) JsonPath.read(payload, "$.eventType")).isEqualTo("PaymentCreated");
        assertThat((String) JsonPath.read(payload, "$.paymentId")).isEqualTo(paymentId);
        assertThat((String) JsonPath.read(payload, "$.amount")).as("money travels as a string").isEqualTo("125.5000");
        assertThat((String) JsonPath.read(payload, "$.currency")).isEqualTo("USD");
        assertThat((String) JsonPath.read(payload, "$.status")).isEqualTo("CREATED");
        assertThat((String) JsonPath.read(payload, "$.occurredAt")).endsWith("Z");
    }

    @Test
    void eachStateTransitionRecordsOneEventInOrder() {
        String paymentId = paymentIdOf(api.create(key("create"), ref()));
        api.authorize(paymentId, key("authorize"));
        api.settle(paymentId, key("settle"));

        assertThat(eventsOf(paymentId)).extracting(e -> e.get("event_type"))
                .containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled");
    }

    @Test
    void replayingARequestDoesNotRecordAnotherEvent() {
        String createKey = key("create");
        String ref = ref();
        String paymentId = paymentIdOf(api.create(createKey, ref));
        api.create(createKey, ref);

        String authorizeKey = key("authorize");
        api.authorize(paymentId, authorizeKey);
        api.authorize(paymentId, authorizeKey);

        assertThat(eventsOf(paymentId)).extracting(e -> e.get("event_type"))
                .containsExactly("PaymentCreated", "PaymentAuthorized");
    }

    @Test
    void parallelDuplicatesRecordExactlyOneEvent() throws Exception {
        String key = key("create");
        String ref = ref();
        int callers = 20;

        ExecutorService pool = Executors.newFixedThreadPool(callers);
        String paymentId;
        try {
            CountDownLatch ready = new CountDownLatch(callers);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return api.create(key, ref);
                }));
            }
            ready.await();
            go.countDown();
            paymentId = null;
            for (Future<ResponseEntity<String>> future : futures) {
                ResponseEntity<String> response = future.get(60, TimeUnit.SECONDS);
                assertThat(response.getStatusCode().value()).isEqualTo(201);
                paymentId = paymentIdOf(response);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(eventsOf(paymentId)).hasSize(1);
    }

    @Test
    void aRejectedTransitionRecordsNoEvent() {
        String paymentId = paymentIdOf(api.create(key("create"), ref()));
        api.authorize(paymentId, key("authorize"));

        ResponseEntity<String> secondAuthorization = api.authorize(paymentId, key("authorize-again"));

        assertThat(secondAuthorization.getStatusCode().value()).isEqualTo(422);
        assertThat(eventsOf(paymentId)).hasSize(2);
    }

    @Test
    void theOutboxCannotBeWrittenOutsideATransaction() {
        assertThatThrownBy(() -> events.record(PaymentEventType.PAYMENT_CREATED, new Payment()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    private List<Map<String, Object>> eventsOf(String paymentId) {
        return jdbc.queryForList(
                "SELECT event_id, event_type, payload, published_at FROM outbox_events WHERE aggregate_id = ?::uuid ORDER BY id",
                paymentId);
    }

    private static String key(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    private static String ref() {
        return "ORDER-" + UUID.randomUUID();
    }
}
