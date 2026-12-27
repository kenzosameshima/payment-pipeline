package com.example.payments.events;

import com.example.httpsecurity.Caller;
import com.example.payments.api.dto.AuthorizePaymentRequest;
import com.example.payments.api.dto.CreatePaymentRequest;
import com.example.payments.api.dto.PaymentResponse;
import com.example.payments.api.dto.SettlePaymentRequest;
import com.example.payments.service.PaymentService;
import com.example.payments.support.PostgresTestConfig;
import com.example.payments.support.RedpandaTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.redpanda.RedpandaContainer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The whole path: a payment change commits an outbox row, the relay forwards it to a real broker,
 * and a real consumer reads it back.
 */
@SpringBootTest(properties = "outbox.relay.poll-interval=100ms")
@Import({PostgresTestConfig.class, RedpandaTestConfig.class})
class PaymentEventDeliveryTest {

    private static final Caller OLGA = new Caller("olga", Set.of("payments:write", "payments:operate"));

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private RedpandaContainer redpanda;

    @Test
    void forwardsEveryTransitionKeyedByPaymentIdInTheOrderItHappened() {
        PaymentResponse payment = lifecycle();
        String paymentId = payment.getPaymentId().toString();

        List<ConsumerRecord<String, String>> records = consume(paymentId, 3, Duration.ofSeconds(30), Duration.ZERO);

        assertThat(records).extracting(ConsumerRecord::key).containsOnly(paymentId);
        assertThat(records).extracting(r -> header(r, "event-type"))
                .containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled");
        assertThat(records).allSatisfy(record -> {
            assertThat(header(record, "event-id")).isEqualTo(JsonPath.read(record.value(), "$.eventId"));
            assertThat((String) JsonPath.read(record.value(), "$.eventType")).isEqualTo(header(record, "event-type"));
            assertThat((String) JsonPath.read(record.value(), "$.paymentId")).isEqualTo(paymentId);
        });
        assertThat(records).extracting(r -> (String) JsonPath.read(r.value(), "$.status"))
                .containsExactly("CREATED", "AUTHORIZED", "SETTLED");
        assertThat(records).as("one partition, so the broker preserves the order").extracting(ConsumerRecord::partition)
                .containsOnly(records.get(0).partition());
    }

    @Test
    void marksEventsPublishedAndNeverSendsThemAgain() {
        PaymentResponse payment = lifecycle();
        String paymentId = payment.getPaymentId().toString();

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM outbox_events WHERE aggregate_id = ?::uuid AND published_at IS NULL",
                        Long.class, paymentId)).isZero());

        // Many relay cycles (100 ms apart) pass while we keep listening.
        List<ConsumerRecord<String, String>> records =
                consume(paymentId, 3, Duration.ofSeconds(30), Duration.ofSeconds(3));

        assertThat(records).as("exactly one record per event, no re-sends").hasSize(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ?::uuid",
                Long.class, paymentId)).isEqualTo(3L);
    }

    private PaymentResponse lifecycle() {
        CreatePaymentRequest create = new CreatePaymentRequest();
        create.setMerchantReference("ORDER-" + UUID.randomUUID());
        create.setAmount(new BigDecimal("42.5"));
        create.setCurrency("EUR");
        PaymentResponse created = paymentService.createPayment(OLGA, create, "create-" + UUID.randomUUID());

        AuthorizePaymentRequest authorize = new AuthorizePaymentRequest();
        authorize.setAuthorizationCode("AUTH-1");
        paymentService.authorizePayment(OLGA, created.getPaymentId(), authorize, "authorize-" + UUID.randomUUID());

        SettlePaymentRequest settle = new SettlePaymentRequest();
        settle.setSettlementReference("SET-1");
        return paymentService.settlePayment(OLGA, created.getPaymentId(), settle, "settle-" + UUID.randomUUID());
    }

    /**
     * Reads the topic from the start and returns the records for one payment. Stops once {@code expected}
     * records have arrived and the {@code extraListen} window (used to catch duplicates) has passed.
     */
    private List<ConsumerRecord<String, String>> consume(String key, int expected, Duration timeout, Duration extraListen) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, redpanda.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);

        List<ConsumerRecord<String, String>> matching = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config)) {
            consumer.subscribe(List.of(PaymentEvents.TOPIC));
            long deadline = System.nanoTime() + timeout.toNanos();
            long listenUntil = 0;
            while (System.nanoTime() < deadline) {
                ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(200));
                polled.forEach(record -> {
                    if (key.equals(record.key())) {
                        matching.add(record);
                    }
                });
                if (matching.size() >= expected && listenUntil == 0) {
                    listenUntil = System.nanoTime() + extraListen.toNanos();
                }
                if (listenUntil != 0 && System.nanoTime() >= listenUntil) {
                    break;
                }
            }
        }
        return matching;
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
