package com.example.orders.saga;

import com.example.httpsecurity.test.TestTokens;
import com.example.orders.order.OrderStatus;
import com.example.orders.support.Events;
import com.example.orders.support.KafkaTestSupport;
import com.example.orders.support.ParticipantSimulator;
import com.example.orders.support.PostgresTestConfig;
import com.example.orders.support.Prices;
import com.example.orders.support.RedpandaTestConfig;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.redpanda.RedpandaContainer;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The whole saga through a real PostgreSQL and a real Redpanda broker: an order placed over HTTP, its commands
 * relayed through the outbox, answers consumed from the events topics. The payment and inventory services are
 * played by a scripted simulator, which can agree, decline, fail, stay silent, answer late or answer twice.
 * Timeouts are shortened (4 s, one retry) so an unanswered step takes seconds, not minutes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "outbox.relay.poll-interval=100ms",
        "saga.timeouts.payment=4s",
        "saga.timeouts.stock=4s",
        "saga.timeouts.settlement=4s",
        "saga.timeouts.compensation=4s",
        "saga.max-retries=1",
        "saga.timeout-scan.interval=500ms",
        "saga.timeout-scan.initial-delay=500ms",
        "messaging.consumer.retry.max-retries=3",
        "messaging.consumer.retry.initial-interval=50ms",
        "messaging.consumer.retry.max-interval=200ms",
        "messaging.dedup.purge.enabled=false"
})
@Import({PostgresTestConfig.class, RedpandaTestConfig.class})
class OrderSagaKafkaTest {

    private static final String ORDER = """
            {"items":[{"sku":"WIDGET-1","quantity":2},{"sku":"GADGET-9","quantity":1}],"amount":"125.5","currency":"USD"}""";

    private TestRestTemplate http;
    private TestRestTemplate operator;

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private RedpandaContainer redpanda;

    @Autowired
    private MeterRegistry meters;

    @BeforeEach
    void setPrices() {
        Prices.set(jdbc, "WIDGET-1", "USD", "50.25");
        Prices.set(jdbc, "GADGET-9", "USD", "25");
    }

    private ParticipantSimulator participants;

    @Autowired
    void callAsACustomer(TestRestTemplate anonymous) {
        http = TestTokens.as(anonymous, "alice", "orders:write", "orders:read");
        operator = TestTokens.as(anonymous, "olga", "orders:operate");
    }

    @BeforeEach
    void startParticipants() throws Exception {
        participants = new ParticipantSimulator(redpanda.getBootstrapServers(), kafka).start();
    }

    @AfterEach
    void stopParticipants() throws Exception {
        participants.close();
    }

    // ---- the happy path ------------------------------------------------------------------------------------------

    @Test
    void anOrderPlacedOverHttpIsConfirmedWhenEveryParticipantAgrees() {
        ResponseEntity<String> placed = place();
        UUID orderId = idOf(placed);

        awaitStatus(orderId, OrderStatus.CONFIRMED);

        assertThat(participants.commandsFor(orderId)).containsExactly("AuthorizePayment", "ReserveStock", "SettlePayment");
        ResponseEntity<String> read = http.getForEntity("/api/v1/orders/" + orderId, String.class);
        assertThat(JsonPath.<String>read(read.getBody(), "$.status")).isEqualTo("CONFIRMED");
        assertThat(JsonPath.<String>read(read.getBody(), "$.paymentId")).as("the payment the saga paid with").isNotNull();
        assertThat(JsonPath.<String>read(read.getBody(), "$.failureReason")).isNull();
    }

    @Test
    void aConfirmedOrderIsRefundedAndItsStockGivenBack() {
        UUID orderId = idOf(place());
        awaitStatus(orderId, OrderStatus.CONFIRMED);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        assertThat(operator.postForEntity("/api/v1/orders/" + orderId + "/refund", new HttpEntity<>("{\"note\":\"returned\"}", headers), String.class)
                .getStatusCode().value()).isEqualTo(200);
        awaitStatus(orderId, OrderStatus.CANCELLED);

        assertThat(participants.commandsFor(orderId)).startsWith("AuthorizePayment", "ReserveStock", "SettlePayment")
                .hasSize(5).contains("RefundPayment", "ReleaseStock");
    }

    // ---- failures that are answered ------------------------------------------------------------------------------

    @Test
    void aDeclinedPaymentRejectsTheOrder() {
        participants.on("AuthorizePayment", command -> List.of(participants.payment(command, "PaymentDeclined", "over the limit")));
        UUID orderId = idOf(place());

        awaitStatus(orderId, OrderStatus.REJECTED);

        assertThat(failureReason(orderId)).isEqualTo("over the limit");
        assertThat(participants.commandsFor(orderId)).as("nothing to undo").containsExactly("AuthorizePayment");
    }

    @Test
    void whenStockIsShortTheOrderIsCancelledAndThePaymentVoided() {
        participants.on("ReserveStock", command -> List.of(participants.inventory(command, "StockReservationFailed",
                "Insufficient stock: WIDGET-1 (requested 2, available 0)")));
        UUID orderId = idOf(place());

        awaitStatus(orderId, OrderStatus.CANCELLED);

        assertThat(failureReason(orderId)).contains("Insufficient stock");
        assertThat(participants.commandsFor(orderId)).containsExactly("AuthorizePayment", "ReserveStock", "VoidPayment");
    }

    @Test
    void aRejectedSettlementCancelsTheOrderAndUndoesBothSides() {
        participants.on("SettlePayment", command -> List.of(participants.payment(command, "PaymentSettlementRejected", "The payment is VOIDED")));
        UUID orderId = idOf(place());

        awaitStatus(orderId, OrderStatus.CANCELLED);

        assertThat(participants.commandsFor(orderId)).containsExactlyInAnyOrder(
                "AuthorizePayment", "ReserveStock", "SettlePayment", "VoidPayment", "ReleaseStock");
        assertThat(failureReason(orderId)).contains("could not be settled");
    }

    // ---- participants that do not answer -------------------------------------------------------------------------

    @Test
    void aPaymentServiceThatNeverAnswersCancelsTheOrderAfterTheTimeout() {
        participants.silentFor("AuthorizePayment");
        UUID orderId = idOf(place());

        awaitStatus(orderId, OrderStatus.CANCELLED);

        assertThat(failureReason(orderId)).isEqualTo("Payment authorization timed out");
        assertThat(participants.commandsFor(orderId)).as("voided in case the authorization happened after all")
                .containsExactly("AuthorizePayment", "VoidPayment");
    }

    @Test
    void anInventoryServiceThatNeverAnswersCancelsTheOrderAfterTheTimeoutAndUndoesBothSides() {
        participants.silentFor("ReserveStock");
        UUID orderId = idOf(place());

        awaitStatus(orderId, OrderStatus.CANCELLED);

        assertThat(failureReason(orderId)).isEqualTo("Stock reservation timed out");
        assertThat(participants.commandsFor(orderId)).containsExactlyInAnyOrder("AuthorizePayment", "ReserveStock", "VoidPayment", "ReleaseStock");
    }

    @Test
    void aCancellationThatIsNotConfirmedTheFirstTimeIsRetriedUntilItIs() {
        participants.on("ReserveStock", command -> List.of(participants.inventory(command, "StockReservationFailed", "Insufficient stock")));
        participants.answerFromAttempt("VoidPayment", 2, command -> List.of(participants.payment(command, "PaymentVoided", null)));
        UUID orderId = idOf(place());

        awaitStatus(orderId, OrderStatus.CANCELLED);

        assertThat(participants.commandsFor(orderId)).as("the void was sent again after the timeout")
                .containsExactly("AuthorizePayment", "ReserveStock", "VoidPayment", "VoidPayment");
    }

    @Test
    void aSettlementThatIsNeverConfirmedNeedsAPersonAndAConfirmationThatArrivesLaterResolvesIt() throws Exception {
        participants.silentFor("SettlePayment");
        UUID orderId = idOf(place());

        awaitStatus(orderId, OrderStatus.NEEDS_ATTENTION);

        assertThat(failureReason(orderId)).contains("settlement was not confirmed after 2 attempts");
        assertThat(participants.commandsFor(orderId)).as("settled, then settled again, and never undone")
                .containsExactly("AuthorizePayment", "ReserveStock", "SettlePayment", "SettlePayment");

        // The settlement had happened after all; the answer was only slow.
        kafka.send("payment.events", UUID.randomUUID().toString(),
                Events.paymentEventJson(UUID.randomUUID(), "PaymentSettled", orderId, paymentIdOf(orderId), null)).get(10, TimeUnit.SECONDS);

        awaitStatus(orderId, OrderStatus.CONFIRMED);
        assertThat(failureReason(orderId)).isNull();
    }

    // ---- delivery problems ---------------------------------------------------------------------------------------

    @Test
    void everyEventDeliveredTwiceStillHasOneEffect() {
        participants.publishEveryEventTwice(true);
        double duplicatesBefore = outcome("duplicate");
        UUID orderId = idOf(place());

        awaitStatus(orderId, OrderStatus.CONFIRMED);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(outcome("duplicate") - duplicatesBefore).as("the repeats were recognised").isGreaterThanOrEqualTo(3.0));
        assertThat(participants.commandsFor(orderId)).as("one command per step, not two").containsExactly("AuthorizePayment", "ReserveStock", "SettlePayment");
    }

    @Test
    void eventsThatAreNotAboutOrdersAreSkippedAndMalformedOnesAreDeadLettered() throws Exception {
        double skippedBefore = outcome("not_for_saga");
        UUID paymentMadeOverHttp = UUID.randomUUID();
        String notAnOrder = Events.httpPaymentEventJson(UUID.randomUUID(), "PaymentSettled", "ORDER-1001", paymentMadeOverHttp);
        String poisonKey = "malformed-" + UUID.randomUUID();

        kafka.send("payment.events", paymentMadeOverHttp.toString(), notAnOrder).get(10, TimeUnit.SECONDS);
        kafka.send("payment.events", poisonKey, "this is not json").get(10, TimeUnit.SECONDS);
        UUID laterOrder = idOf(place());

        List<ConsumerRecord<String, String>> deadLetters = KafkaTestSupport.read(redpanda.getBootstrapServers(), "payment.events.DLT",
                record -> poisonKey.equals(record.key()), 1, Duration.ofSeconds(30), Duration.ofSeconds(1));
        assertThat(deadLetters).hasSize(1);
        assertThat(KafkaTestSupport.header(deadLetters.get(0), "kafka_dlt-exception-stacktrace")).contains("MalformedEventException");
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(outcome("not_for_saga") - skippedBefore).as("a payment that is not an order's was skipped").isGreaterThanOrEqualTo(1.0));
        awaitStatus(laterOrder, OrderStatus.CONFIRMED);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private ResponseEntity<String> place() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "order-" + UUID.randomUUID());
        ResponseEntity<String> response = http.postForEntity("/api/v1/orders", new HttpEntity<>(ORDER, headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        return response;
    }

    private static UUID idOf(ResponseEntity<String> response) {
        return UUID.fromString(JsonPath.read(response.getBody(), "$.id"));
    }

    private UUID paymentIdOf(UUID orderId) {
        String order = http.getForObject("/api/v1/orders/" + orderId, String.class);
        return UUID.fromString(JsonPath.read(order, "$.paymentId"));
    }

    private void awaitStatus(UUID orderId, OrderStatus expected) {
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(statusOf(orderId)).as("status of order " + orderId).isEqualTo(expected));
    }

    private OrderStatus statusOf(UUID orderId) {
        return OrderStatus.valueOf(jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId));
    }

    private String failureReason(UUID orderId) {
        return jdbc.queryForObject("SELECT failure_reason FROM orders WHERE id = ?", String.class, orderId);
    }

    private double outcome(String outcome) {
        return meters.counter("orders.saga.events", "outcome", outcome).count();
    }
}
