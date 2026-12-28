package com.example.orders.saga;

import com.example.httpsecurity.Caller;
import com.example.messaging.outbox.OutboxWriter;
import com.example.orders.api.CreateOrderRequest;
import com.example.orders.api.CreateOrderRequest.ItemRequest;
import com.example.orders.order.Order;
import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.saga.OrderSaga.Outcome;
import com.example.orders.support.Events;
import com.example.orders.support.PostgresTestConfig;
import com.example.orders.support.Prices;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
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
 * The saga's state machine against a real PostgreSQL, driven by calling the saga with the events the participants
 * would send. The relay, the Kafka listener and the timeout scan are off, so every command the saga decides to send
 * stays in the outbox where it can be inspected, and nothing else moves the order.
 */
@SpringBootTest(properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false"
})
@Import(PostgresTestConfig.class)
class OrderSagaTest {

    @Autowired
    private OrderService orders;

    @Autowired
    private OrderSaga saga;

    @Autowired
    private OrderRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MeterRegistry meters;

    @MockitoSpyBean
    private OutboxWriter outbox;

    @BeforeEach
    void setPrices() {
        Prices.set(jdbc, "WIDGET-1", "USD", "50.25");
        Prices.set(jdbc, "GADGET-9", "USD", "25");
    }

    // ---- the happy path ------------------------------------------------------------------------------------------

    @Test
    void walksThroughPaymentStockAndSettlementToConfirmed() {
        UUID orderId = placed();
        UUID paymentId = UUID.randomUUID();
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        assertThat(order(orderId).deadlineAt()).as("a wait is running").isNotNull();
        assertThat(commands(orderId)).containsExactly("AuthorizePayment");

        assertThat(saga.on(Events.paymentAuthorized(orderId, paymentId))).isEqualTo(Outcome.APPLIED);
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.AWAITING_STOCK);
        assertThat(order(orderId).paymentId()).isEqualTo(paymentId);
        assertThat(commands(orderId)).containsExactly("AuthorizePayment", "ReserveStock");

        assertThat(saga.on(Events.stockReserved(orderId))).isEqualTo(Outcome.APPLIED);
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.AWAITING_SETTLEMENT);
        assertThat(commands(orderId)).containsExactly("AuthorizePayment", "ReserveStock", "SettlePayment");

        assertThat(saga.on(Events.paymentSettled(orderId, order(orderId).paymentId()))).isEqualTo(Outcome.APPLIED);
        Order done = order(orderId);
        assertThat(done.status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(done.deadlineAt()).as("nothing is being waited for").isNull();
        assertThat(done.failureReason()).isNull();
        assertThat(commands(orderId)).as("no compensation on the happy path").containsExactly("AuthorizePayment", "ReserveStock", "SettlePayment");
    }

    @Test
    void measuresHowLongACustomerWaitedForAConfirmedOrder() {
        Timer waits = meters.timer("orders.confirmation");
        long before = waits.count();
        UUID confirmed = placed();
        jdbc.update("UPDATE orders SET created_at = created_at - interval '90 seconds' WHERE id = ?", confirmed);
        saga.on(Events.paymentAuthorized(confirmed, UUID.randomUUID()));
        saga.on(Events.stockReserved(confirmed));
        assertThat(waits.count()).as("not confirmed yet").isEqualTo(before);

        saga.on(Events.paymentSettled(confirmed, order(confirmed).paymentId()));
        UUID declined = placed();
        saga.on(Events.paymentDeclined(declined, "card refused"));

        assertThat(waits.count()).as("the declined order does not count").isEqualTo(before + 1);
        assertThat(waits.max(TimeUnit.SECONDS)).isBetween(90.0, 120.0);
    }

    @Test
    void sendsEachCommandToTheRightTopicKeyedByTheOrderWithItsPayload() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        saga.on(Events.stockReserved(orderId));

        assertThat(jdbc.queryForList("SELECT topic FROM outbox_events WHERE aggregate_id = ? ORDER BY id", String.class, orderId))
                .containsExactly("payment.commands", "inventory.commands", "payment.commands");
        String authorize = payload(orderId, "AuthorizePayment");
        assertThat(JsonPath.<String>read(authorize, "$.orderId")).isEqualTo(orderId.toString());
        assertThat(JsonPath.<String>read(authorize, "$.amount")).isEqualTo("125.5000");
        assertThat(JsonPath.<String>read(authorize, "$.currency")).isEqualTo("USD");
        String reserve = payload(orderId, "ReserveStock");
        assertThat(JsonPath.<List<String>>read(reserve, "$.items[*].sku")).containsExactly("GADGET-9", "WIDGET-1");
        assertThat(JsonPath.<String>read(reserve, "$.commandType")).isEqualTo("ReserveStock");
        assertThat(payload(orderId, "SettlePayment")).doesNotContain("items").doesNotContain("amount");
    }

    // ---- failures ----------------------------------------------------------------------------------------------

    @Test
    void aDeclinedPaymentRejectsTheOrderWithNothingToUndo() {
        UUID orderId = placed();

        saga.on(Events.paymentDeclined(orderId, "The amount exceeds the authorization limit of 10000.00"));

        Order rejected = order(orderId);
        assertThat(rejected.status()).isEqualTo(OrderStatus.REJECTED);
        assertThat(rejected.failureReason()).contains("authorization limit");
        assertThat(rejected.deadlineAt()).isNull();
        assertThat(commands(orderId)).as("nothing was done, so nothing is undone").containsExactly("AuthorizePayment");
    }

    @Test
    void whenStockCannotBeReservedThePaymentAuthorizationIsVoided() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));

        saga.on(Events.stockReservationFailed(orderId, "Insufficient stock: WIDGET-1 (requested 2, available 0)"));

        Order cancelling = order(orderId);
        assertThat(cancelling.status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(cancelling.voidPaymentPending()).isTrue();
        assertThat(cancelling.releaseStockPending()).as("nothing is held, so there is no stock to release").isFalse();
        assertThat(cancelling.failureReason()).contains("Insufficient stock");
        assertThat(cancelling.deadlineAt()).as("the compensation is being waited for").isNotNull();
        assertThat(commands(orderId)).containsExactly("AuthorizePayment", "ReserveStock", "VoidPayment");

        saga.on(Events.paymentVoided(orderId));

        Order cancelled = order(orderId);
        assertThat(cancelled.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(cancelled.deadlineAt()).isNull();
        assertThat(cancelled.failureReason()).as("the reason survives, so the customer can be told").contains("Insufficient stock");
    }

    @Test
    void aRejectedSettlementUndoesBothTheStockAndThePaymentAndFinishesWhenBothAreConfirmedInEitherOrder() {
        for (boolean stockFirst : new boolean[]{true, false}) {
            UUID orderId = placed();
            saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
            saga.on(Events.stockReserved(orderId));

            saga.on(Events.paymentSettlementRejected(orderId, "The payment is VOIDED; only AUTHORIZED payments can be settled"));

            Order cancelling = order(orderId);
            assertThat(cancelling.status()).isEqualTo(OrderStatus.CANCELLING);
            assertThat(cancelling.voidPaymentPending() && cancelling.releaseStockPending()).isTrue();
            assertThat(cancelling.failureReason()).contains("could not be settled").contains("VOIDED");
            assertThat(commands(orderId)).containsExactly("AuthorizePayment", "ReserveStock", "SettlePayment", "VoidPayment", "ReleaseStock");

            saga.on(stockFirst ? Events.stockReleased(orderId) : Events.paymentVoided(orderId));
            assertThat(order(orderId).status()).as("one confirmation is not enough").isEqualTo(OrderStatus.CANCELLING);
            saga.on(stockFirst ? Events.paymentVoided(orderId) : Events.stockReleased(orderId));

            assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
        }
    }

    @Test
    void aPaymentThatIsAlreadySettledCannotBeVoidedSoTheOrderNeedsAPerson() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        saga.on(Events.stockReservationFailed(orderId, "Insufficient stock"));

        saga.on(Events.paymentVoidRejected(orderId, "The payment is already SETTLED and cannot be voided"));

        Order stuck = order(orderId);
        assertThat(stuck.status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(stuck.failureReason()).contains("Insufficient stock").contains("must be refunded").contains("already SETTLED");
        assertThat(stuck.deadlineAt()).as("automation has stopped").isNull();
        assertThat(stuck.voidPaymentPending()).as("the payment is still not voided").isTrue();
    }

    // ---- what is known about the money ----------------------------------------------------------------------------

    @Test
    void aVoidRefusedBecauseThePaymentIsSettledSaysTheMoneyWasTaken() {
        UUID orderId = undoingPaymentAndStock();
        assertThat(order(orderId).paymentTaken()).as("nobody has said so").isFalse();

        saga.on(Events.paymentVoidRejected(orderId, "SETTLED", "no"));

        assertThat(order(orderId).paymentTaken()).isTrue();
        assertThat(order(orderId).failureReason()).contains("must be refunded");
    }

    /** The reason is for people; only the status says how the payment stands. */
    @Test
    void aVoidRefusedForAnythingElseDoesNotSayTheMoneyWasTaken() {
        for (String status : Arrays.asList("AUTHORIZED", "SOMETHING_NEW", null)) {
            UUID orderId = undoingPaymentAndStock();

            saga.on(Events.paymentVoidRejected(orderId, status, "Refused by the provider, it is not SETTLED"));

            assertThat(order(orderId).status()).as(status).isEqualTo(OrderStatus.NEEDS_ATTENTION);
            assertThat(order(orderId).paymentTaken()).as(status).isFalse();
            assertThat(order(orderId).failureReason()).contains("could not be voided").doesNotContain("must be refunded");
        }
    }

    @Test
    void aSettlementThatArrivesWhileTheOrderIsBeingUndoneIsRememberedAndDoesNotConfirmIt() {
        UUID orderId = undoingPaymentAndStock();
        UUID paymentId = order(orderId).paymentId();

        assertThat(saga.on(Events.paymentSettled(orderId, paymentId))).isEqualTo(Outcome.APPLIED);

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(order(orderId).paymentTaken()).isTrue();
        assertThat(saga.on(Events.paymentSettled(orderId, paymentId))).as("nothing new").isEqualTo(Outcome.IGNORED_STALE);
    }

    /** The payment service never says both. If it does, the customer may be charged, so the order must not end quietly. */
    @Test
    void anOrderWhosePaymentIsSaidToBeBothSettledAndVoidedIsNotCancelled() {
        for (boolean settledFirst : new boolean[]{true, false}) {
            UUID orderId = undoingPaymentAndStock();
            SagaEvent settled = Events.paymentSettled(orderId, order(orderId).paymentId());

            saga.on(settledFirst ? settled : Events.paymentVoided(orderId));
            saga.on(settledFirst ? Events.paymentVoided(orderId) : settled);
            saga.on(Events.stockReleased(orderId));

            assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
            assertThat(order(orderId).paymentTaken()).isTrue();
            assertThat(order(orderId).voidPaymentPending()).isTrue();
        }
    }

    @Test
    void aSettlementOfAnotherPaymentWhileTheOrderIsBeingUndoneNeedsAPerson() {
        UUID orderId = undoingPaymentAndStock();
        SagaEvent wrong = Events.paymentSettled(orderId, UUID.randomUUID());

        assertThat(saga.on(wrong)).isEqualTo(Outcome.APPLIED);

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(order(orderId).paymentTaken()).isTrue();
        assertThat(order(orderId).failureReason()).contains("could not be settled").contains(wrong.paymentId().toString());
    }

    // ---- the payment has to be the order's ---------------------------------------------------------------------------

    @Test
    void anAuthorizationForAnotherAmountOrCurrencyIsVoidedInsteadOfAccepted() {
        for (SagaEvent wrong : List.of(
                Events.paymentAuthorized(placed(), UUID.randomUUID(), new BigDecimal("0.0100"), "USD"),
                Events.paymentAuthorized(placed(), UUID.randomUUID(), new BigDecimal("125.5000"), "JPY"))) {

            assertThat(saga.on(wrong)).isEqualTo(Outcome.APPLIED);

            Order cancelling = order(wrong.orderId());
            assertThat(cancelling.status()).isEqualTo(OrderStatus.CANCELLING);
            assertThat(cancelling.failureReason()).contains(wrong.amount().toPlainString()).contains("125.5000 USD");
            assertThat(commands(wrong.orderId())).containsExactly("AuthorizePayment", "VoidPayment");
        }
    }

    @Test
    void aSettlementOfAnotherPaymentOrAmountNeedsAPersonInsteadOfConfirmingTheOrder() {
        for (boolean otherPayment : new boolean[]{true, false}) {
            UUID orderId = placed();
            UUID paymentId = UUID.randomUUID();
            saga.on(Events.paymentAuthorized(orderId, paymentId));
            saga.on(Events.stockReserved(orderId));
            SagaEvent wrong = otherPayment
                    ? Events.paymentSettled(orderId, UUID.randomUUID())
                    : Events.paymentSettled(orderId, paymentId, new BigDecimal("0.0100"), "USD");

            assertThat(saga.on(wrong)).isEqualTo(Outcome.APPLIED);
            assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
            assertThat(order(orderId).failureReason()).contains(wrong.paymentId().toString()).contains(wrong.amount().toPlainString());

            assertThat(saga.on(otherPayment ? Events.paymentSettled(orderId, UUID.randomUUID()) : Events.paymentSettled(orderId, paymentId, new BigDecimal("0.0100"), "USD")))
                    .as("nor does the same answer again").isEqualTo(Outcome.IGNORED_STALE);
            saga.on(Events.paymentSettled(orderId, paymentId));
            assertThat(order(orderId).status()).as("the right one does").isEqualTo(OrderStatus.CONFIRMED);
        }
    }

    // ---- exactly once, and events that do not fit ------------------------------------------------------------------

    @Test
    void aRedeliveredEventIsAppliedOnce() {
        UUID orderId = placed();
        SagaEvent authorized = Events.paymentAuthorized(orderId, UUID.randomUUID());

        Outcome first = saga.on(authorized);
        Outcome second = saga.on(authorized);

        assertThat(List.of(first, second)).containsExactly(Outcome.APPLIED, Outcome.DUPLICATE);
        assertThat(commands(orderId)).as("one ReserveStock, not two").containsExactly("AuthorizePayment", "ReserveStock");
    }

    @Test
    void aSecondEventForAStepThatIsAlreadyDoneIsIgnored() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));

        Outcome repeated = saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));

        assertThat(repeated).isEqualTo(Outcome.IGNORED_STALE);
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.AWAITING_STOCK);
        assertThat(commands(orderId)).containsExactly("AuthorizePayment", "ReserveStock");
    }

    @Test
    void anEventForAStepTheOrderHasNotReachedIsIgnored() {
        UUID orderId = placed();

        assertThat(saga.on(Events.stockReserved(orderId))).as("still waiting for the payment").isEqualTo(Outcome.IGNORED_STALE);
        assertThat(saga.on(Events.paymentSettled(orderId, order(orderId).paymentId()))).isEqualTo(Outcome.IGNORED_STALE);
        assertThat(saga.on(Events.paymentVoided(orderId))).as("nothing is being undone").isEqualTo(Outcome.IGNORED_STALE);

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        assertThat(commands(orderId)).containsExactly("AuthorizePayment");
    }

    @Test
    void aLateAnswerToAStepThatWasAbandonedChangesNothing() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        saga.on(Events.stockReservationFailed(orderId, "Insufficient stock"));

        // The reservation answer was a failure and the saga moved on to undoing; a stale "reserved" must not revive it.
        Outcome late = saga.on(Events.stockReserved(orderId));

        assertThat(late).isEqualTo(Outcome.IGNORED_STALE);
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(commands(orderId)).doesNotContain("SettlePayment");
    }

    @Test
    void anEventForAnUnknownOrderIsIgnored() {
        assertThat(saga.on(Events.stockReserved(UUID.randomUUID()))).isEqualTo(Outcome.IGNORED_UNKNOWN_ORDER);
    }

    @Test
    void manyConcurrentDeliveriesOfOneEventApplyItOnce() throws Exception {
        UUID orderId = placed();
        SagaEvent authorized = Events.paymentAuthorized(orderId, UUID.randomUUID());

        List<Outcome> outcomes = inParallel(20, () -> saga.on(authorized));

        assertThat(outcomes).filteredOn(o -> o == Outcome.APPLIED).as("exactly one consumer applies it").hasSize(1);
        assertThat(outcomes).filteredOn(o -> o == Outcome.DUPLICATE).hasSize(19);
        assertThat(commands(orderId)).containsExactly("AuthorizePayment", "ReserveStock");
    }

    @Test
    void twoContradictoryAnswersRaceAndExactlyOneWins() throws Exception {
        for (int round = 0; round < 8; round++) {
            UUID orderId = placed();
            saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
            SagaEvent reserved = Events.stockReserved(orderId);
            SagaEvent failed = Events.stockReservationFailed(orderId, "Insufficient stock");

            List<Outcome> outcomes = inParallel(List.of(() -> saga.on(reserved), () -> saga.on(failed)));

            assertThat(outcomes).as("round " + round).containsExactlyInAnyOrder(Outcome.APPLIED, Outcome.IGNORED_STALE);
            OrderStatus status = order(orderId).status();
            if (status == OrderStatus.AWAITING_SETTLEMENT) {
                assertThat(commands(orderId)).containsExactly("AuthorizePayment", "ReserveStock", "SettlePayment");
            } else {
                assertThat(status).isEqualTo(OrderStatus.CANCELLING);
                assertThat(commands(orderId)).containsExactly("AuthorizePayment", "ReserveStock", "VoidPayment");
            }
        }
    }

    @Test
    void aFailureWhileSendingTheNextCommandLeavesTheOrderWhereItWasAndTheEventApplicable() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        SagaEvent reserved = Events.stockReserved(orderId);
        // The command cannot be written the first time. Stub the spy behind the transactional proxy.
        OutboxWriter spy = AopTestUtils.getUltimateTargetObject(outbox);
        doThrow(new IllegalStateException("outbox unavailable")).doCallRealMethod()
                .when(spy).record(any(), any(), any(), any(), any());

        assertThatThrownBy(() -> saga.on(reserved)).hasMessageContaining("outbox unavailable");

        assertThat(order(orderId).status()).as("the step did not advance without its command").isEqualTo(OrderStatus.AWAITING_STOCK);
        assertThat(saga.on(reserved)).as("the claim rolled back with it, so the same event can still be applied").isEqualTo(Outcome.APPLIED);
        assertThat(commands(orderId)).containsExactly("AuthorizePayment", "ReserveStock", "SettlePayment");
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private UUID placed() {
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new ItemRequest("WIDGET-1", 2), new ItemRequest("GADGET-9", 1)), new BigDecimal("125.50"), "USD");
        return orders.place(new Caller("alice", Set.of()), request, "key-" + UUID.randomUUID()).id();
    }

    /** A refused settlement: both the payment and the stock are being undone. */
    private UUID undoingPaymentAndStock() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        saga.on(Events.stockReserved(orderId));
        saga.on(Events.paymentSettlementRejected(orderId, "refused"));
        return orderId;
    }

    private Order order(UUID id) {
        return repository.findById(id).orElseThrow();
    }

    private List<String> commands(UUID orderId) {
        return jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY id", String.class, orderId);
    }

    private String payload(UUID orderId, String commandType) {
        return jdbc.queryForObject("SELECT payload FROM outbox_events WHERE aggregate_id = ? AND event_type = ? ORDER BY id LIMIT 1",
                String.class, orderId, commandType);
    }

    private <T> List<T> inParallel(int callers, Callable<T> call) throws Exception {
        List<Callable<T>> calls = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            calls.add(call);
        }
        return inParallel(calls);
    }

    /** Releases all callers at the same instant to maximise contention. */
    private <T> List<T> inParallel(List<Callable<T>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        try {
            CountDownLatch ready = new CountDownLatch(calls.size());
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> call : calls) {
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
