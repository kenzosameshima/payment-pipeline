package com.example.payments.commands;

import com.example.messaging.outbox.OutboxWriter;
import com.example.payments.commands.PaymentCommandHandler.Outcome;
import com.example.payments.provider.ProviderWorker;
import com.example.payments.repository.RefundRequests;
import com.example.payments.support.Commands;
import com.example.payments.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
@SpringBootTest(properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false",
        "payments.provider.worker.enabled=false"})
@Import(PostgresTestConfig.class)
class PaymentCommandHandlerTest {

    @Autowired
    private PaymentCommandHandler handler;

    @Autowired
    private ProviderWorker worker;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MeterRegistry meters;

    @MockitoSpyBean
    private OutboxWriter outbox;

    @MockitoSpyBean
    private RefundRequests refundRequests;

    // ---- authorization ------------------------------------------------------------------------------------

    @Test
    void authorizesAPaymentForTheOrder() {
        UUID orderId = UUID.randomUUID();

        assertThat(handle(Commands.authorize(orderId, "125.50", "USD"))).isEqualTo(Outcome.REQUESTED);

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

        assertThat(handle(Commands.authorize(orderId, "10000.00", "USD"))).isEqualTo(Outcome.REQUESTED);
    }

    @Test
    void declinesAnAmountOverTheLimitAndSaysWhy() {
        UUID orderId = UUID.randomUUID();

        assertThat(handle(Commands.authorize(orderId, "10000.01", "USD"))).isEqualTo(Outcome.DECLINED);

        Map<String, Object> payment = paymentOf(orderId);
        assertThat(payment.get("status")).isEqualTo("DECLINED");
        assertThat((String) payment.get("decline_reason")).contains("authorization limit of 10000.00");
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentDeclined");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.reason")).contains("authorization limit");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.status")).isEqualTo("DECLINED");
    }

    /** 10000 is a lot of dollars, little in yen and three times as much in Kuwaiti dinars. */
    @ParameterizedTest
    @CsvSource({"USD, 10000.00, 10000.01", "BRL, 50000.00, 50000.01", "JPY, 1000000, 1000001", "KWD, 3000.000, 3000.001"})
    void eachCurrencyHasItsOwnLimit(String currency, String atTheLimit, String overTheLimit) {
        UUID declined = UUID.randomUUID();

        assertThat(handle(Commands.authorize(UUID.randomUUID(), atTheLimit, currency))).isEqualTo(Outcome.REQUESTED);
        assertThat(handle(Commands.authorize(declined, overTheLimit, currency))).isEqualTo(Outcome.DECLINED);

        assertThat(JsonPath.<String>read(lastEvent(declined), "$.reason")).isEqualTo("The amount exceeds the authorization limit of " + atTheLimit);
    }

    /** Nobody has said how much of it is too much, so the provider is not asked, and the order hears a decline like any other. */
    @Test
    void declinesACurrencyWithoutALimitHoweverSmallTheAmount() {
        UUID orderId = UUID.randomUUID();

        assertThat(handle(Commands.authorize(orderId, "0.01", "CHF"))).isEqualTo(Outcome.DECLINED);

        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentDeclined");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.reason")).isEqualTo("There is no authorization limit for CHF, so it is not accepted");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_operations WHERE payment_id = ?", Long.class, paymentOf(orderId).get("id"))).isZero();
    }

    @Test
    void eventsWithoutAReasonCarryNoReasonField() {
        UUID orderId = UUID.randomUUID();
        handle(Commands.authorize(orderId, "10", "USD"));

        assertThat(lastEvent(orderId)).doesNotContain("reason");
    }

    // ---- exactly once ----------------------------------------------------------------------------------------

    @Test
    void aRedeliveredCommandIsAppliedOnce() {
        UUID orderId = UUID.randomUUID();
        PaymentCommand command = Commands.authorize(orderId, "50", "EUR");

        Outcome first = handle(command);
        Outcome second = handle(command);

        assertThat(List.of(first, second)).containsExactly(Outcome.REQUESTED, Outcome.DUPLICATE);
        assertThat(paymentCount(orderId)).isEqualTo(1);
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized");
    }

    @Test
    void aSecondAuthorizationForTheSameOrderIsIgnored() {
        UUID orderId = UUID.randomUUID();
        handle(Commands.authorize(orderId, "50", "EUR"));

        Outcome outcome = handle(Commands.authorize(orderId, "50", "EUR"));

        assertThat(outcome).as("a different command id, but the order already has its payment").isEqualTo(Outcome.ALREADY_DONE);
        assertThat(paymentCount(orderId)).isEqualTo(1);
    }

    @Test
    void manyConcurrentDeliveriesOfOneCommandApplyItOnce() throws Exception {
        UUID orderId = UUID.randomUUID();
        PaymentCommand command = Commands.authorize(orderId, "75", "USD");

        List<Outcome> outcomes = inParallel(20, () -> handle(command));

        assertThat(outcomes).filteredOn(o -> o == Outcome.REQUESTED).as("exactly one consumer applies it").hasSize(1);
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

        assertThatThrownBy(() -> handle(command)).hasMessageContaining("outbox unavailable");

        assertThat(paymentCount(orderId)).as("nothing was left behind by the failed attempt").isZero();
        assertThat(handle(command)).as("the claim rolled back with it").isEqualTo(Outcome.REQUESTED);
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized");
    }

    // ---- settlement ------------------------------------------------------------------------------------------

    @Test
    void settlesAnAuthorizedPayment() {
        UUID orderId = authorized();

        assertThat(handle(Commands.settle(orderId))).isEqualTo(Outcome.REQUESTED);

        assertThat(paymentOf(orderId).get("status")).isEqualTo("SETTLED");
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled");
    }

    @Test
    void settlingAnAlreadySettledPaymentChangesNothingButAcknowledgesAgain() {
        UUID orderId = authorized();
        handle(Commands.settle(orderId));

        Outcome outcome = handle(Commands.settle(orderId));

        assertThat(outcome).isEqualTo(Outcome.ALREADY_DONE);
        assertThat(paymentOf(orderId).get("status")).isEqualTo("SETTLED");
        assertThat(eventTypes(orderId)).as("a sender that retried hears the outcome again")
                .containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled", "PaymentSettled");
    }

    @Test
    void refusesToSettleAVoidedPaymentAndSaysSo() {
        UUID orderId = authorized();
        handle(Commands.voidPayment(orderId));

        Outcome outcome = handle(Commands.settle(orderId));

        assertThat(outcome).isEqualTo(Outcome.REJECTED);
        assertThat(paymentOf(orderId).get("status")).as("the state is untouched").isEqualTo("VOIDED");
        assertThat(eventTypes(orderId).get(eventTypes(orderId).size() - 1)).isEqualTo("PaymentSettlementRejected");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.reason")).contains("VOIDED").contains("only AUTHORIZED");
    }

    @Test
    void refusesToSettleADeclinedPayment() {
        UUID orderId = UUID.randomUUID();
        handle(Commands.authorize(orderId, "99999", "USD"));

        assertThat(handle(Commands.settle(orderId))).isEqualTo(Outcome.REJECTED);
        assertThat(paymentOf(orderId).get("status")).isEqualTo("DECLINED");
    }

    // ---- voiding ---------------------------------------------------------------------------------------------

    @Test
    void voidsAnAuthorizedPayment() {
        UUID orderId = authorized();

        assertThat(handle(Commands.voidPayment(orderId))).isEqualTo(Outcome.REQUESTED);

        Map<String, Object> payment = paymentOf(orderId);
        assertThat(payment.get("status")).isEqualTo("VOIDED");
        assertThat(payment.get("voided_at")).isNotNull();
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentVoided");
    }

    @Test
    void voidingAnAlreadyVoidedOrDeclinedPaymentChangesNothingButAcknowledgesAgain() {
        UUID voided = authorized();
        handle(Commands.voidPayment(voided));
        UUID declined = UUID.randomUUID();
        handle(Commands.authorize(declined, "99999", "USD"));

        assertThat(handle(Commands.voidPayment(voided))).isEqualTo(Outcome.ALREADY_DONE);
        assertThat(handle(Commands.voidPayment(declined))).isEqualTo(Outcome.ALREADY_DONE);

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
        handle(Commands.settle(orderId));

        Outcome outcome = handle(Commands.voidPayment(orderId));

        assertThat(outcome).isEqualTo(Outcome.REJECTED);
        assertThat(paymentOf(orderId).get("status")).as("money already moved: the state is untouched").isEqualTo("SETTLED");
        assertThat(eventTypes(orderId).get(eventTypes(orderId).size() - 1)).isEqualTo("PaymentVoidRejected");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.reason")).contains("already SETTLED");
    }

    // ---- refunds ---------------------------------------------------------------------------------------------

    @Test
    void refundsASettledPayment() {
        UUID orderId = settled();
        double refundsBefore = meters.counter("payments.transitions", "status", "REFUNDED").count();
        double callsBefore = meters.counter("payments.provider.calls", "kind", "REFUND", "outcome", "approved").count();

        assertThat(handle(Commands.refund(orderId))).isEqualTo(Outcome.REQUESTED);

        assertThat(paymentOf(orderId).get("status")).isEqualTo("REFUNDED");
        assertThat(eventTypes(orderId)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled", "PaymentRefunded");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.status")).isEqualTo("REFUNDED");
        assertThat(lastEvent(orderId)).doesNotContain("reason");
        assertThat(meters.counter("payments.transitions", "status", "REFUNDED").count() - refundsBefore).isEqualTo(1);
        assertThat(meters.counter("payments.provider.calls", "kind", "REFUND", "outcome", "approved").count() - callsBefore).isEqualTo(1);
    }

    @Test
    void refundingARefundedPaymentChangesNothingButAcknowledgesAgain() {
        UUID orderId = refunded();

        assertThat(handle(Commands.refund(orderId))).isEqualTo(Outcome.ALREADY_DONE);

        assertThat(paymentOf(orderId).get("status")).isEqualTo("REFUNDED");
        assertThat(eventTypes(orderId)).as("a sender that retried hears the outcome again").endsWith("PaymentSettled", "PaymentRefunded", "PaymentRefunded");
    }

    @Test
    void keepsTheCommandThatAskedForARefundAndNoOther() {
        UUID orderId = settled();
        PaymentCommand first = Commands.refund(orderId);
        handler.handle(first);
        handler.handle(Commands.refund(orderId)); // while the provider is being asked
        handle(Commands.refund(orderId));         // and after it answered: neither asks for anything

        assertThat(refundRequestsOf(orderId)).singleElement().satisfies(request -> {
            assertThat(request.get("requested_by")).isEqualTo(first.commandId().toString());
            assertThat(request.get("reason")).as("a command carries none").isNull();
            assertThat(request.get("requested_at")).isNotNull();
        });
    }

    /** Without a record of who asked, the provider must not be asked either. */
    @Test
    void nothingIsAskedOfTheProviderIfWhoAskedCannotBeKept() {
        UUID orderId = settled();
        PaymentCommand command = Commands.refund(orderId);
        doThrow(new IllegalStateException("cannot be kept")).doCallRealMethod().when(refundRequests).add(any(), any(), any());

        assertThatThrownBy(() -> handle(command)).hasMessageContaining("cannot be kept");

        assertThat(worker.runReady()).isZero();
        assertThat(paymentOf(orderId).get("status")).isEqualTo("SETTLED");
        assertThat(handle(command)).as("the command can still be applied").isEqualTo(Outcome.REQUESTED);
        assertThat(paymentOf(orderId).get("status")).isEqualTo("REFUNDED");
    }

    @Test
    void aRejectedRefundLeavesNoRequestBehind() {
        UUID orderId = authorized();

        assertThat(handle(Commands.refund(orderId))).isEqualTo(Outcome.REJECTED);

        assertThat(refundRequestsOf(orderId)).isEmpty();
    }

    @Test
    void aRedeliveredRefundIsAppliedOnce() {
        UUID orderId = settled();
        PaymentCommand command = Commands.refund(orderId);

        assertThat(List.of(handle(command), handle(command))).containsExactly(Outcome.REQUESTED, Outcome.DUPLICATE);

        assertThat(eventTypes(orderId)).endsWith("PaymentSettled", "PaymentRefunded");
    }

    @Test
    void refusesToRefundAPaymentThatIsNotSettledAndSaysSo() {
        UUID declined = UUID.randomUUID();
        handle(Commands.authorize(declined, "99999", "USD"));
        UUID voided = authorized();
        handle(Commands.voidPayment(voided));
        UUID authorized = authorized();
        UUID created = UUID.randomUUID();
        handler.handle(Commands.authorize(created, "100", "USD")); // and the provider is not asked yet

        Map.of(created, "CREATED", declined, "DECLINED", voided, "VOIDED", authorized, "AUTHORIZED").forEach((orderId, status) -> {
            assertThat(handler.handle(Commands.refund(orderId))).as(status).isEqualTo(Outcome.REJECTED);
            assertThat(paymentOf(orderId).get("status")).as("the state is untouched").isEqualTo(status);
            assertThat(eventTypes(orderId)).endsWith("PaymentRefundRejected");
            assertThat(JsonPath.<String>read(lastEvent(orderId), "$.status")).isEqualTo(status);
            assertThat(JsonPath.<String>read(lastEvent(orderId), "$.reason"))
                    .isEqualTo("The payment is " + status + "; only SETTLED payments can be refunded");
        });
    }

    @Test
    void refusesToSettleOrVoidARefundedPaymentAndSaysSo() {
        UUID orderId = refunded();

        assertThat(handle(Commands.settle(orderId))).isEqualTo(Outcome.REJECTED);
        assertThat(eventTypes(orderId)).endsWith("PaymentRefunded", "PaymentSettlementRejected");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.reason")).contains("REFUNDED").contains("only AUTHORIZED");

        assertThat(handle(Commands.voidPayment(orderId))).isEqualTo(Outcome.REJECTED);
        assertThat(eventTypes(orderId)).endsWith("PaymentSettlementRejected", "PaymentVoidRejected");
        assertThat(JsonPath.<String>read(lastEvent(orderId), "$.reason")).isEqualTo("The payment is already REFUNDED and cannot be voided");

        assertThat(paymentOf(orderId).get("status")).isEqualTo("REFUNDED");
    }

    // ---- no payment ------------------------------------------------------------------------------------------

    @Test
    void settlingAnOrderWithoutAPaymentChangesNothing() {
        UUID orderId = UUID.randomUUID();

        assertThat(handle(Commands.settle(orderId))).isEqualTo(Outcome.PAYMENT_NOT_FOUND);

        assertThat(paymentCount(orderId)).isZero();
    }

    @Test
    void refundingAnOrderWithoutAPaymentChangesNothing() {
        UUID orderId = UUID.randomUUID();

        assertThat(handle(Commands.refund(orderId))).isEqualTo(Outcome.PAYMENT_NOT_FOUND);

        assertThat(paymentCount(orderId)).isZero();
    }

    @Test
    void voidingAnOrderWithoutAPaymentAnswersEveryTime() {
        UUID orderId = UUID.randomUUID();

        assertThat(handle(Commands.voidPayment(orderId))).isEqualTo(Outcome.VOIDED);
        assertThat(handle(Commands.voidPayment(orderId))).as("a retry is answered again").isEqualTo(Outcome.ALREADY_DONE);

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
        handle(Commands.voidPayment(orderId));

        assertThat(handle(Commands.authorize(orderId, "100", "USD"))).isEqualTo(Outcome.ALREADY_DONE);

        assertThat(paymentCount(orderId)).isZero();
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private UUID authorized() {
        UUID orderId = UUID.randomUUID();
        assertThat(handle(Commands.authorize(orderId, "100", "USD"))).isEqualTo(Outcome.REQUESTED);
        return orderId;
    }

    private UUID settled() {
        UUID orderId = authorized();
        assertThat(handle(Commands.settle(orderId))).isEqualTo(Outcome.REQUESTED);
        return orderId;
    }

    private UUID refunded() {
        UUID orderId = settled();
        assertThat(handle(Commands.refund(orderId))).isEqualTo(Outcome.REQUESTED);
        return orderId;
    }

    private List<Map<String, Object>> refundRequestsOf(UUID orderId) {
        return jdbc.queryForList("SELECT r.* FROM payment_refund_requests r JOIN payments p ON p.id = r.payment_id WHERE p.order_id = ?", orderId);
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

    /** Applies the command, and then whatever it asked of the payment provider. */
    private Outcome handle(PaymentCommand command) {
        Outcome outcome = handler.handle(command);
        while (worker.runReady() > 0) {
            // until the provider has answered everything
        }
        return outcome;
    }
}
