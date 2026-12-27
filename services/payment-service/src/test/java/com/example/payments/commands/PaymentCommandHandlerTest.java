package com.example.payments.commands;

import com.example.messaging.outbox.OutboxWriter;
import com.example.payments.commands.PaymentCommandHandler.Outcome;
import com.example.payments.support.Commands;
import com.example.payments.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * The command handler against a real PostgreSQL, with the relay and the Kafka listener off so every row stays
 * where it can be inspected. Tests share the database, so each uses its own order id.
 */
@SpringBootTest(properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class PaymentCommandHandlerTest {

    @Autowired
    private PaymentCommandHandler handler;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private OutboxWriter outbox;

    // ---- authorization ------------------------------------------------------------------------------------

    @Test
    void authorizesAPaymentForTheOrder() {
        UUID orderId = UUID.randomUUID();

        assertThat(handler.handle(Commands.authorize(orderId, "125.50", "USD"))).isEqualTo(Outcome.AUTHORIZED);

        Map<String, Object> payment = paymentOf(orderId);
        assertThat(payment.get("status")).isEqualTo("AUTHORIZED");
        assertThat(payment.get("merchant_reference")).as("the order id is the merchant reference").isEqualTo(orderId.toString());
        assertThat(payment.get("amount").toString()).isEqualTo("125.5000");
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.merchantReference")).isEqualTo(orderId.toString());
    }

    @Test
    void authorizesAnAmountExactlyAtTheLimit() {
        UUID orderId = UUID.randomUUID();

        assertThat(handler.handle(Commands.authorize(orderId, "10000.00", "USD"))).isEqualTo(Outcome.AUTHORIZED);
    }

    @Test
    void declinesAnAmountOverTheLimitAndSaysWhy() {
        UUID orderId = UUID.randomUUID();

        assertThat(handler.handle(Commands.authorize(orderId, "10000.01", "USD"))).isEqualTo(Outcome.DECLINED);

        Map<String, Object> payment = paymentOf(orderId);
        assertThat(payment.get("status")).isEqualTo("DECLINED");
        assertThat((String) payment.get("decline_reason")).contains("authorization limit of 10000.00");
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentDeclined");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.reason")).contains("authorization limit");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.status")).isEqualTo("DECLINED");
    }

    @Test
    void eventsWithoutAReasonCarryNoReasonField() {
        UUID orderId = UUID.randomUUID();
        handler.handle(Commands.authorize(orderId, "10", "USD"));

        assertThat(lastEvent(orderId)).doesNotContain("reason");
    }

    // ---- exactly once ----------------------------------------------------------------------------------------

    @Test
    void aRedeliveredCommandIsAppliedOnce() {
        UUID orderId = UUID.randomUUID();
        PaymentCommand command = Commands.authorize(orderId, "50", "EUR");

        Outcome first = handler.handle(command);
        Outcome second = handler.handle(command);

        assertThat(List.of(first, second)).containsExactly(Outcome.AUTHORIZED, Outcome.DUPLICATE);
        assertThat(paymentCount(orderId)).isEqualTo(1);
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized");
    }

    @Test
    void aSecondAuthorizationForTheSameOrderIsIgnored() {
        UUID orderId = UUID.randomUUID();
        handler.handle(Commands.authorize(orderId, "50", "EUR"));

        Outcome outcome = handler.handle(Commands.authorize(orderId, "50", "EUR"));

        assertThat(outcome).as("a different command id, but the order already has its payment").isEqualTo(Outcome.ALREADY_DONE);
        assertThat(paymentCount(orderId)).isEqualTo(1);
    }

    @Test
    void manyConcurrentDeliveriesOfOneCommandApplyItOnce() throws Exception {
        UUID orderId = UUID.randomUUID();
        PaymentCommand command = Commands.authorize(orderId, "75", "USD");

        List<Outcome> outcomes = inParallel(20, () -> handler.handle(command));

        assertThat(outcomes).filteredOn(o -> o == Outcome.AUTHORIZED).as("exactly one consumer applies it").hasSize(1);
        assertThat(outcomes).filteredOn(o -> o == Outcome.DUPLICATE).hasSize(19);
        assertThat(paymentCount(orderId)).isEqualTo(1);
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized");
    }

    @Test
    void aFailureAfterTheClaimReleasesTheCommandSoARetryCanApplyIt() {
        UUID orderId = UUID.randomUUID();
        PaymentCommand command = Commands.authorize(orderId, "20", "USD");
        // The first event cannot be written; the next attempt works. Stub the spy behind the transactional proxy.
        OutboxWriter spy = AopTestUtils.getUltimateTargetObject(outbox);
        doThrow(new IllegalStateException("outbox unavailable")).doCallRealMethod()
                .when(spy).record(any(), any(), any(), any(), any());

        assertThatThrownBy(() -> handler.handle(command)).hasMessageContaining("outbox unavailable");

        assertThat(paymentCount(orderId)).as("nothing was left behind by the failed attempt").isZero();
        assertThat(handler.handle(command)).as("the claim rolled back with it").isEqualTo(Outcome.AUTHORIZED);
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized");
    }

    // ---- settlement ------------------------------------------------------------------------------------------

    @Test
    void settlesAnAuthorizedPayment() {
        UUID orderId = authorized();

        assertThat(handler.handle(Commands.settle(orderId))).isEqualTo(Outcome.SETTLED);

        assertThat(paymentOf(orderId).get("status")).isEqualTo("SETTLED");
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled");
    }

    @Test
    void settlingAnAlreadySettledPaymentChangesNothingButAcknowledgesAgain() {
        UUID orderId = authorized();
        handler.handle(Commands.settle(orderId));

        Outcome outcome = handler.handle(Commands.settle(orderId));

        assertThat(outcome).isEqualTo(Outcome.ALREADY_DONE);
        assertThat(paymentOf(orderId).get("status")).isEqualTo("SETTLED");
        assertThat(eventTypes(orderId)).as("a sender that retried hears the outcome again")
                .containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled", "PaymentSettled");
    }

    @Test
    void refusesToSettleAVoidedPaymentAndSaysSo() {
        UUID orderId = authorized();
        handler.handle(Commands.voidPayment(orderId));

        Outcome outcome = handler.handle(Commands.settle(orderId));

        assertThat(outcome).isEqualTo(Outcome.REJECTED);
        assertThat(paymentOf(orderId).get("status")).as("the state is untouched").isEqualTo("VOIDED");
        assertThat(eventTypes(orderId).get(eventTypes(orderId).size() - 1)).isEqualTo("PaymentSettlementRejected");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.reason")).contains("VOIDED").contains("only AUTHORIZED");
    }

    @Test
    void refusesToSettleADeclinedPayment() {
        UUID orderId = UUID.randomUUID();
        handler.handle(Commands.authorize(orderId, "99999", "USD"));

        assertThat(handler.handle(Commands.settle(orderId))).isEqualTo(Outcome.REJECTED);
        assertThat(paymentOf(orderId).get("status")).isEqualTo("DECLINED");
    }

    // ---- voiding ---------------------------------------------------------------------------------------------

    @Test
    void voidsAnAuthorizedPayment() {
        UUID orderId = authorized();

        assertThat(handler.handle(Commands.voidPayment(orderId))).isEqualTo(Outcome.VOIDED);

        Map<String, Object> payment = paymentOf(orderId);
        assertThat(payment.get("status")).isEqualTo("VOIDED");
        assertThat(payment.get("voided_at")).isNotNull();
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentVoided");
    }

    @Test
    void voidingAnAlreadyVoidedOrDeclinedPaymentChangesNothingButAcknowledgesAgain() {
        UUID voided = authorized();
        handler.handle(Commands.voidPayment(voided));
        UUID declined = UUID.randomUUID();
        handler.handle(Commands.authorize(declined, "99999", "USD"));

        assertThat(handler.handle(Commands.voidPayment(voided))).isEqualTo(Outcome.ALREADY_DONE);
        assertThat(handler.handle(Commands.voidPayment(declined))).isEqualTo(Outcome.ALREADY_DONE);

        assertThat(paymentOf(voided).get("status")).isEqualTo("VOIDED");
        assertThat(eventTypes(voided)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentVoided", "PaymentVoided");
        assertThat(paymentOf(declined).get("status")).as("a declined payment stays declined").isEqualTo("DECLINED");
        assertThat(eventTypes(declined)).containsExactly("PaymentCreated", "PaymentDeclined", "PaymentVoided");
        assertThat(JsonPath.<String>read(lastEvent(declined), "$.reason")).contains("Nothing to void");
        assertThat(JsonPath.<String>read(lastEvent(declined), "$.status")).isEqualTo("DECLINED");
    }

    @Test
    void refusesToVoidASettledPaymentAndSaysSo() {
        UUID orderId = authorized();
        handler.handle(Commands.settle(orderId));

        Outcome outcome = handler.handle(Commands.voidPayment(orderId));

        assertThat(outcome).isEqualTo(Outcome.REJECTED);
        assertThat(paymentOf(orderId).get("status")).as("money already moved: the state is untouched").isEqualTo("SETTLED");
        assertThat(eventTypes(orderId).get(eventTypes(orderId).size() - 1)).isEqualTo("PaymentVoidRejected");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.reason")).contains("already SETTLED");
    }

    // ---- no payment ------------------------------------------------------------------------------------------

    @Test
    void settlingAnOrderWithoutAPaymentChangesNothing() {
        UUID orderId = UUID.randomUUID();

        assertThat(handler.handle(Commands.settle(orderId))).isEqualTo(Outcome.PAYMENT_NOT_FOUND);

        assertThat(paymentCount(orderId)).isZero();
    }

    @Test
    void voidingAnOrderWithoutAPaymentAnswersEveryTime() {
        UUID orderId = UUID.randomUUID();

        assertThat(handler.handle(Commands.voidPayment(orderId))).isEqualTo(Outcome.VOIDED);
        assertThat(handler.handle(Commands.voidPayment(orderId))).as("a retry is answered again").isEqualTo(Outcome.ALREADY_DONE);

        List<String> events = jdbc.queryForList("SELECT payload FROM outbox_events WHERE aggregate_id = ?", String.class, orderId);
        assertThat(events).hasSize(2).allSatisfy(event -> {
            assertThat(JsonPath.<String>read(event, "$.eventType")).isEqualTo("PaymentVoided");
            assertThat(JsonPath.<String>read(event, "$.orderId")).isEqualTo(orderId.toString());
            assertThat(JsonPath.<String>read(event, "$.reason")).contains("no payment");
        });
        assertThat(paymentCount(orderId)).isZero();
    }

    /** The authorization was dead-lettered, the order given up, and then someone reprocessed the dead letter. */
    @Test
    void anAuthorizationThatArrivesAfterItsVoidDoesNotAuthorizeAnything() {
        UUID orderId = UUID.randomUUID();
        handler.handle(Commands.voidPayment(orderId));

        assertThat(handler.handle(Commands.authorize(orderId, "100", "USD"))).isEqualTo(Outcome.ALREADY_DONE);

        assertThat(paymentCount(orderId)).isZero();
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private UUID authorized() {
        UUID orderId = UUID.randomUUID();
        assertThat(handler.handle(Commands.authorize(orderId, "100", "USD"))).isEqualTo(Outcome.AUTHORIZED);
        return orderId;
    }

    private Map<String, Object> paymentOf(UUID orderId) {
        return jdbc.queryForMap("SELECT * FROM payments WHERE merchant_reference = ?", orderId.toString());
    }

    private long paymentCount(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM payments WHERE merchant_reference = ?", Long.class, orderId.toString());
    }

    private List<String> eventTypes(UUID orderId) {
        return jdbc.queryForList(eventsSql("event_type"), String.class, orderId.toString());
    }

    private String lastEvent(UUID orderId) {
        List<String> payloads = jdbc.queryForList(eventsSql("payload"), String.class, orderId.toString());
        return payloads.get(payloads.size() - 1);
    }

    private static String eventsSql(String column) {
        return "SELECT e." + column + " FROM outbox_events e JOIN payments p ON p.id = e.aggregate_id "
                + "WHERE p.merchant_reference = ? ORDER BY e.id";
    }

    /** Releases all callers at the same instant to maximise contention. */
    private <T> List<T> inParallel(int callers, java.util.concurrent.Callable<T> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            CountDownLatch ready = new CountDownLatch(callers);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return call.call();
                }));
            }
            ready.await();
            go.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
