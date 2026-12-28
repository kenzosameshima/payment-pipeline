package com.example.orders.saga;

import com.example.httpsecurity.Caller;
import com.example.orders.api.CreateOrderRequest;
import com.example.orders.api.CreateOrderRequest.ItemRequest;
import com.example.orders.order.Intervention;
import com.example.orders.order.InterventionRefusedException;
import com.example.orders.order.InterventionRepository;
import com.example.orders.order.Order;
import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.support.Events;
import com.example.orders.support.PostgresTestConfig;
import com.example.orders.support.Prices;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * What an operator can do for an order the saga has given up on, against a real PostgreSQL. Nothing moves the order but
 * the test: the events are applied by hand, and deadlines are moved into the past instead of waited for.
 */
@SpringBootTest(properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false",
        "saga.max-retries=1"
})
@Import(PostgresTestConfig.class)
class OrderInterventionTest {

    @Autowired
    private OrderService orders;

    @Autowired
    private OrderSaga saga;

    @Autowired
    private OrderRepository repository;

    @Autowired
    private InterventionRepository interventions;

    @Autowired
    private MeterRegistry registry;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setPrices() {
        Prices.set(jdbc, "WIDGET-1", "USD", "62.75");
    }

    // ---- retry ---------------------------------------------------------------------------------------------------

    @Test
    void retryingAnUnansweredSettlementAsksForItAgainAndTheAnswerConfirmsTheOrder() {
        UUID orderId = settlementUnanswered();
        int sent = commands(orderId).size();

        saga.retry(orderId, "olga", "the payment service is back");

        Order retried = order(orderId);
        assertThat(retried.status()).isEqualTo(OrderStatus.AWAITING_SETTLEMENT);
        assertThat(retried.attempts()).as("a full set of retries again").isZero();
        assertThat(retried.deadlineAt()).as("a new wait is running").isAfter(OffsetDateTime.now());
        assertThat(commandsAfter(orderId, sent)).containsExactly("SettlePayment");

        saga.on(Events.paymentSettled(orderId, retried.paymentId()));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(order(orderId).failureReason()).isNull();
    }

    @Test
    void retryingACancellationSendsOnlyWhatIsStillPending() {
        UUID both = cancellationUnanswered();
        UUID releaseOnly = cancellationUnanswered();
        saga.on(Events.paymentVoided(releaseOnly));
        int sent = commands(both).size();

        saga.retry(both, "olga", "both services are back");
        saga.retry(releaseOnly, "olga", "both services are back");

        assertThat(commandsAfter(both, sent)).containsExactly("VoidPayment", "ReleaseStock");
        assertThat(commandsAfter(releaseOnly, sent)).as("the void was confirmed").containsExactly("ReleaseStock");
        for (UUID orderId : List.of(both, releaseOnly)) {
            assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
            assertThat(order(orderId).attempts()).isZero();
            assertThat(order(orderId).deadlineAt()).isAfter(OffsetDateTime.now());
        }

        saga.on(Events.stockReleased(releaseOnly));
        assertThat(order(releaseOnly).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void aRetryThatIsNotAnsweredEitherNeedsAPersonAgainWithoutRepeatingTheReason() {
        for (UUID orderId : List.of(settlementUnanswered(), cancellationUnanswered())) {
            String reason = order(orderId).failureReason();

            saga.retry(orderId, "olga", "trying again");
            timeOutUntilAttentionIsNeeded(orderId);

            assertThat(order(orderId).failureReason()).isEqualTo(reason);
            assertThat(order(orderId).deadlineAt()).isNull();
        }
    }

    @Test
    void onlyAnOrderThatNeedsAttentionCanBeRetried() {
        UUID waiting = authorized();
        int sent = commands(waiting).size();

        assertThatThrownBy(() -> saga.retry(waiting, "olga", "hurry up"))
                .isInstanceOf(InterventionRefusedException.class).hasMessageContaining("AWAITING_STOCK");

        assertThat(order(waiting).status()).isEqualTo(OrderStatus.AWAITING_STOCK);
        assertThat(commandsAfter(waiting, sent)).isEmpty();
    }

    // ---- resolve -------------------------------------------------------------------------------------------------

    @Test
    void anOrderWhoseSettlementAPersonHasCheckedCanBeConfirmedByHand() {
        UUID orderId = settlementUnanswered();
        int sent = commands(orderId).size();

        saga.resolve(orderId, OrderStatus.CONFIRMED, "olga", "the provider shows it captured");

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(order(orderId).failureReason()).isNull();
        assertThat(commandsAfter(orderId, sent)).as("it moves no money and no stock").isEmpty();
        assertThat(interventions.findByOrder(orderId)).singleElement().satisfies(intervention -> {
            assertThat(intervention.action()).isEqualTo(Intervention.Action.RESOLVE);
            assertThat(intervention.statusAfter()).isEqualTo(OrderStatus.CONFIRMED);
        });
    }

    /** The settlement may still happen, so the order is undone like any other instead of being closed at once. */
    @Test
    void cancellingAnOrderWhoseSettlementIsUnknownUndoesItAndWaitsForTheAnswers() {
        UUID orderId = settlementUnanswered();
        String reason = order(orderId).failureReason();
        int sent = commands(orderId).size();

        saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "the customer gave up");

        Order cancelling = order(orderId);
        assertThat(cancelling.status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(cancelling.attempts()).isZero();
        assertThat(cancelling.deadlineAt()).isAfter(OffsetDateTime.now());
        assertThat(cancelling.failureReason()).as("what went wrong before is not lost").startsWith(reason).contains("Cancelled by an operator");
        assertThat(commandsAfter(orderId, sent)).containsExactly("VoidPayment", "ReleaseStock");
        assertThat(interventions.findByOrder(orderId)).singleElement().satisfies(intervention -> {
            assertThat(intervention.action()).isEqualTo(Intervention.Action.RESOLVE);
            assertThat(intervention.statusAfter()).isEqualTo(OrderStatus.CANCELLING);
        });

        saga.on(Events.stockReleased(orderId));
        assertThat(order(orderId).status()).as("the payment is not voided yet").isEqualTo(OrderStatus.CANCELLING);
        saga.on(Events.paymentVoided(orderId));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void cancellingAnOrderThatTurnsOutToBePaidNeedsAPersonAgainAndEndsWithARefund() {
        UUID orderId = settlementUnanswered();
        String reason = order(orderId).failureReason();
        saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "the customer gave up");

        saga.on(Events.paymentSettled(orderId, order(orderId).paymentId()));
        assertThat(order(orderId).status()).as("it is being cancelled").isEqualTo(OrderStatus.CANCELLING);
        saga.on(Events.paymentVoidRejected(orderId, "The payment is already SETTLED and cannot be voided"));
        saga.on(Events.stockReleased(orderId));

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(order(orderId).voidPaymentPending()).isTrue();
        assertThat(order(orderId).failureReason()).startsWith(reason).contains("must be refunded");

        assertThatThrownBy(() -> saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "just close it"))
                .isInstanceOf(InterventionRefusedException.class).hasMessageContaining("refund it");
        saga.refund(orderId, "olga", "the customer gave up");
        saga.on(Events.paymentRefunded(orderId, order(orderId).paymentId()));
        saga.on(Events.stockReleased(orderId));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(interventions.findByOrder(orderId)).extracting(Intervention::action)
                .containsExactly(Intervention.Action.RESOLVE, Intervention.Action.REFUND);
    }

    @Test
    void cancellingAnOrderWithOnlyItsStockLeftToReleaseClosesItAtOnce() {
        UUID voided = cancellationUnanswered();
        saga.on(Events.paymentVoided(voided));
        UUID refunded = refundUnanswered();
        saga.on(Events.paymentRefunded(refunded, order(refunded).paymentId()));

        for (UUID orderId : List.of(voided, refunded)) {
            String reason = order(orderId).failureReason();
            int sent = commands(orderId).size();

            saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "the inventory service is gone for good");

            assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(order(orderId).failureReason()).isEqualTo(reason);
            assertThat(commandsAfter(orderId, sent)).containsExactly("ReleaseStock");
        }
    }

    /** Nobody has said that the payment was voided, so it may still be taken. */
    @Test
    void cancellingAnOrderWhoseVoidWasNeverAnsweredUndoesItAgainInsteadOfClosingIt() {
        UUID orderId = cancellationUnanswered();
        String reason = order(orderId).failureReason();
        int sent = commands(orderId).size();

        saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "it was voided at the provider");

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(order(orderId).attempts()).isZero();
        assertThat(order(orderId).failureReason()).isEqualTo(reason + "; Cancelled by an operator");
        assertThat(commandsAfter(orderId, sent)).containsExactly("VoidPayment", "ReleaseStock");

        timeOutUntilAttentionIsNeeded(orderId);
        saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "again");
        assertThat(order(orderId).status()).as("however often").isEqualTo(OrderStatus.CANCELLING);
        assertThat(order(orderId).failureReason()).as("said once").isEqualTo(reason + "; Cancelled by an operator");
        saga.on(Events.paymentVoided(orderId));
        saga.on(Events.stockReleased(orderId));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    /** A void does not give back what was taken, so neither asking for it again nor closing the order helps the customer. */
    @Test
    void anOrderWhoseMoneyWasTakenIsNeitherRetriedNorCancelledOnlyRefunded() {
        UUID voidRefused = undoing();
        saga.on(Events.paymentVoidRejected(voidRefused, "SETTLED", "too late"));
        UUID settledMeanwhile = undoing();
        saga.on(Events.paymentSettled(settledMeanwhile, order(settledMeanwhile).paymentId()));
        timeOutUntilAttentionIsNeeded(settledMeanwhile);
        assertThat(order(settledMeanwhile).failureReason()).contains("the money was taken and must be refunded");

        for (UUID orderId : List.of(voidRefused, settledMeanwhile)) {
            assertThatItIsRefused(orderId, () -> saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "close it"), "refund it");
            assertThatItIsRefused(orderId, () -> saga.retry(orderId, "olga", "try again"), "refund it");
        }
    }

    @Test
    void anOrderPaidWithTheWrongAmountIsNotCancelledWithoutARefund() {
        UUID orderId = authorized();
        saga.on(Events.stockReserved(orderId));
        saga.on(Events.paymentSettled(orderId, order(orderId).paymentId(), new BigDecimal("0.0100"), "USD"));

        assertThatItIsRefused(orderId, () -> saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "close it"), "refund it");
    }

    /** The answer will not change by asking, so a person settles it outside the system and the note says how. */
    @Test
    void anOrderWhoseRefundTheProviderRefusedIsClosedAtOnce() {
        UUID orderId = refunding();
        saga.on(Events.paymentRefundRejected(orderId, "SETTLED", "refused"));
        String reason = order(orderId).failureReason();
        int sent = commands(orderId).size();

        saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "paid back by bank transfer, ticket 4711");

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(order(orderId).failureReason()).isEqualTo(reason);
        assertThat(commandsAfter(orderId, sent)).containsExactly("ReleaseStock");
        assertThat(interventions.findByOrder(orderId).getLast().note()).isEqualTo("paid back by bank transfer, ticket 4711");
    }

    /**
     * Confirmed by hand, then refunded, and the payment turns out not to be settled. Its settlement may still be on the way, so
     * this is no proof that the customer is not charged. Voiding it finds out.
     */
    @Test
    void anOrderWhosePaymentWasNotThereToRefundIsVoidedInsteadOfClosed() {
        for (String status : Arrays.asList("AUTHORIZED", "VOIDED", "SOMETHING_NEW", null)) {
            UUID orderId = settlementUnanswered();
            saga.resolve(orderId, OrderStatus.CONFIRMED, "olga", "looks fine");
            saga.refund(orderId, "olga", "returned");
            saga.on(Events.paymentRefundRejected(orderId, status, "only SETTLED payments can be refunded"));
            int sent = commands(orderId).size();

            saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "close it");

            assertThat(order(orderId).status()).as(status).isEqualTo(OrderStatus.CANCELLING);
            assertThat(commandsAfter(orderId, sent)).containsExactly("VoidPayment", "ReleaseStock");
            saga.on(Events.paymentVoided(orderId));
            saga.on(Events.stockReleased(orderId));
            assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
        }
    }

    @Test
    void anOrderWhoseRefundWasTheWrongOneIsClosedByAPersonWhoHasLooked() {
        UUID orderId = refunding();
        saga.on(Events.paymentRefunded(orderId, order(orderId).paymentId(), new BigDecimal("0.0100"), "USD"));

        saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "the rest was paid back by bank transfer");

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void anOrderWhoseRefundWasNeverAnsweredIsNotClosedButRetried() {
        UUID neverAnswered = refundUnanswered();
        UUID refusedOnceThenNotAnswered = refunding();
        saga.on(Events.paymentRefundRejected(refusedOnceThenNotAnswered, "SETTLED", "refused"));
        saga.retry(refusedOnceThenNotAnswered, "olga", "try again");
        timeOutUntilAttentionIsNeeded(refusedOnceThenNotAnswered);

        for (UUID orderId : List.of(neverAnswered, refusedOnceThenNotAnswered)) {
            assertThatItIsRefused(orderId, () -> saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "close it"), "retry it");
        }
    }

    /** The provider would not release a hold, and never will. The money cannot be taken any more, so a person may close the order. */
    @Test
    void anOrderWhoseVoidWasRefusedWithoutTheMoneyBeingTakenIsClosedAtOnce() {
        UUID held = undoing();
        saga.on(Events.paymentVoidRejected(held, "AUTHORIZED", "The provider refused"));
        UUID unclear = undoing();
        saga.on(Events.paymentVoidRejected(unclear, null, "The provider refused"));

        saga.resolve(held, OrderStatus.CANCELLED, "olga", "the hold runs out on Friday");
        saga.resolve(unclear, OrderStatus.CANCELLED, "olga", "the hold runs out on Friday");

        assertThat(order(held).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(order(unclear).status()).as("the answer did not say how the payment stands").isEqualTo(OrderStatus.CANCELLING);
    }

    /** Undoing has begun, so the stock may be back on the shelf or the payment voided: confirming would promise both. */
    @Test
    void anOrderThatIsBeingUndoneCannotBeConfirmedByHand() {
        UUID nothingConfirmed = cancellationUnanswered();
        UUID stockReleased = cancellationUnanswered();
        saga.on(Events.stockReleased(stockReleased));
        UUID paymentVoided = cancellationUnanswered();
        saga.on(Events.paymentVoided(paymentVoided));
        UUID settledButUndone = authorized();
        saga.on(Events.stockReserved(settledButUndone));
        saga.on(Events.paymentSettlementRejected(settledButUndone, "refused"));
        saga.on(Events.stockReleased(settledButUndone));
        saga.on(Events.paymentVoidRejected(settledButUndone, "The payment is already SETTLED and cannot be voided"));

        UUID refundUnanswered = refundUnanswered();
        UUID refundRefused = refunding();
        saga.on(Events.paymentRefundRejected(refundRefused, "SETTLED", "refused"));

        for (UUID orderId : List.of(nothingConfirmed, stockReleased, paymentVoided, settledButUndone, refundUnanswered, refundRefused)) {
            assertThatThrownBy(() -> saga.resolve(orderId, OrderStatus.CONFIRMED, "olga", "looks fine"))
                    .isInstanceOf(InterventionRefusedException.class).hasMessageContaining("being undone");
            assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
            assertThat(interventions.findByOrder(orderId)).extracting(Intervention::action).doesNotContain(Intervention.Action.RESOLVE);
        }
    }

    @Test
    void onlyAnOrderThatNeedsAttentionCanBeResolvedAndOnlyOnce() {
        UUID waiting = authorized();
        UUID resolved = settlementUnanswered();
        saga.resolve(resolved, OrderStatus.CONFIRMED, "olga", "checked");

        for (UUID orderId : List.of(waiting, resolved)) {
            OrderStatus before = order(orderId).status();
            assertThatThrownBy(() -> saga.resolve(orderId, OrderStatus.CANCELLED, "otto", "checked too"))
                    .isInstanceOf(InterventionRefusedException.class).hasMessageContaining(before.name());
            assertThat(order(orderId).status()).isEqualTo(before);
        }
    }

    @Test
    void lateAnswersDoNotChangeAnOrderResolvedByHand() {
        UUID confirmed = settlementUnanswered();
        saga.resolve(confirmed, OrderStatus.CONFIRMED, "olga", "checked");
        UUID cancelled = refunding();
        saga.on(Events.paymentRefundRejected(cancelled, "SETTLED", "refused"));
        saga.resolve(cancelled, OrderStatus.CANCELLED, "olga", "checked");

        assertThat(List.of(confirmed, cancelled)).extracting(id -> order(id).status())
                .containsExactly(OrderStatus.CONFIRMED, OrderStatus.CANCELLED);
        for (UUID orderId : List.of(confirmed, cancelled)) {
            Order before = order(orderId);
            int sent = commands(orderId).size();
            for (SagaEvent late : List.of(
                    Events.paymentSettled(orderId, before.paymentId()),
                    Events.paymentSettlementRejected(orderId, "refused"),
                    Events.paymentVoided(orderId),
                    Events.paymentVoidRejected(orderId, "refused"),
                    Events.paymentRefunded(orderId, before.paymentId()),
                    Events.paymentRefundRejected(orderId, "SETTLED", "refused"),
                    Events.stockReserved(orderId),
                    Events.stockReleased(orderId))) {
                assertThat(saga.on(late)).as(late.type() + " in " + before.status()).isEqualTo(OrderSaga.Outcome.IGNORED_STALE);
            }
            assertThat(order(orderId)).usingRecursiveComparison().isEqualTo(before);
            assertThat(commandsAfter(orderId, sent)).isEmpty();
        }
    }

    // ---- at the same time ----------------------------------------------------------------------------------------

    @Test
    void twoOperatorsAtOnceTakeTurnsAndTheSecondIsRefused() throws Exception {
        for (int round = 0; round < 8; round++) {
            UUID orderId = settlementUnanswered();

            List<Boolean> accepted = atOnce(
                    () -> accepted(() -> saga.resolve(orderId, OrderStatus.CONFIRMED, "olga", "captured")),
                    () -> accepted(() -> saga.resolve(orderId, OrderStatus.CANCELLED, "otto", "not captured")));

            assertThat(accepted).as("round " + round).containsExactlyInAnyOrder(true, false);
            assertThat(interventions.findByOrder(orderId)).singleElement()
                    .extracting(Intervention::statusAfter).isEqualTo(order(orderId).status());
        }
    }

    @Test
    void anOperatorAndALateAnswerAtOnceTakeTurns() throws Exception {
        for (int round = 0; round < 8; round++) {
            UUID orderId = settlementUnanswered();
            SagaEvent settled = Events.paymentSettled(orderId, order(orderId).paymentId());

            List<Boolean> accepted = atOnce(
                    () -> accepted(() -> saga.resolve(orderId, OrderStatus.CANCELLED, "olga", "not captured")),
                    () -> saga.on(settled) == OrderSaga.Outcome.APPLIED);

            assertThat(accepted.getLast()).as("the answer counts, whoever is first").isTrue();
            assertThat(order(orderId).paymentTaken()).isTrue();
            assertThat(order(orderId).status()).as("round " + round).isEqualTo(accepted.getFirst() ? OrderStatus.CANCELLING : OrderStatus.CONFIRMED);
        }
    }

    // ---- the record and the metrics ----------------------------------------------------------------------------------------------

    @Test
    void everyInterventionIsRecorded() {
        UUID orderId = cancellationUnanswered();
        saga.retry(orderId, "olga", "first try");
        timeOutUntilAttentionIsNeeded(orderId);
        saga.retry(orderId, "otto", "second try");

        List<Intervention> recorded = interventions.findByOrder(orderId);

        assertThat(recorded).extracting(Intervention::operator, Intervention::note).containsExactly(tuple("olga", "first try"), tuple("otto", "second try"));
        assertThat(recorded).allSatisfy(intervention -> {
            assertThat(intervention.action()).isEqualTo(Intervention.Action.RETRY);
            assertThat(intervention.statusBefore()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
            assertThat(intervention.statusAfter()).isEqualTo(OrderStatus.CANCELLING);
        });
        assertThat(recorded.getLast().createdAt()).isEqualTo(order(orderId).updatedAt());
    }

    @Test
    void anInterventionThatCannotBeRecordedDoesNotHappen() {
        UUID orderId = settlementUnanswered();
        int sent = commands(orderId).size();

        assertThatThrownBy(() -> saga.retry(orderId, "olga", "n".repeat(501))).isInstanceOf(DataAccessException.class);

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(commandsAfter(orderId, sent)).isEmpty();
    }

    @Test
    void onlyInterventionsThatHappenAreCountedAsTransitions() {
        UUID confirmed = settlementUnanswered();
        UUID refused = cancellationUnanswered();
        double before = transitionsTo(OrderStatus.CONFIRMED);

        saga.resolve(confirmed, OrderStatus.CONFIRMED, "olga", "checked");
        assertThat(accepted(() -> saga.resolve(refused, OrderStatus.CONFIRMED, "olga", "checked"))).isFalse();

        assertThat(transitionsTo(OrderStatus.CONFIRMED) - before).isEqualTo(1);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private UUID authorized() {
        CreateOrderRequest request = new CreateOrderRequest(List.of(new ItemRequest("WIDGET-1", 2)), new BigDecimal("125.50"), "USD");
        UUID orderId = orders.place(new Caller("alice", Set.of()), request, "key-" + UUID.randomUUID()).id();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        return orderId;
    }

    /** Paid for and stocked, but nobody knows whether the payment was settled. */
    private UUID settlementUnanswered() {
        UUID orderId = authorized();
        saga.on(Events.stockReserved(orderId));
        timeOutUntilAttentionIsNeeded(orderId);
        return orderId;
    }

    /** The reservation was never answered, and neither was the undoing of it and of the payment. */
    private UUID cancellationUnanswered() {
        UUID orderId = authorized();
        overdue(orderId);
        saga.expireOverdue();
        timeOutUntilAttentionIsNeeded(orderId);
        return orderId;
    }

    /** A refused settlement: both the payment and the stock are being undone. */
    private UUID undoing() {
        UUID orderId = authorized();
        saga.on(Events.stockReserved(orderId));
        saga.on(Events.paymentSettlementRejected(orderId, "refused"));
        return orderId;
    }

    /** Paid and confirmed, then returned: the refund and the release are being waited for. */
    private UUID refunding() {
        UUID orderId = authorized();
        saga.on(Events.stockReserved(orderId));
        saga.on(Events.paymentSettled(orderId, order(orderId).paymentId()));
        saga.refund(orderId, "olga", "returned");
        return orderId;
    }

    private UUID refundUnanswered() {
        UUID orderId = refunding();
        timeOutUntilAttentionIsNeeded(orderId);
        return orderId;
    }

    /** Refused with this reason, and nothing changed, sent or recorded. */
    private void assertThatItIsRefused(UUID orderId, Runnable intervention, String why) {
        Order before = order(orderId);
        int sent = commands(orderId).size();
        int recorded = interventions.findByOrder(orderId).size();
        assertThatThrownBy(intervention::run).isInstanceOf(InterventionRefusedException.class).hasMessageContaining(why);
        assertThat(order(orderId)).usingRecursiveComparison().isEqualTo(before);
        assertThat(commandsAfter(orderId, sent)).isEmpty();
        assertThat(interventions.findByOrder(orderId)).hasSize(recorded);
    }

    /** One wait and one retry (saga.max-retries=1), neither answered. */
    private void timeOutUntilAttentionIsNeeded(UUID orderId) {
        for (int attempt = 0; attempt < 2; attempt++) {
            overdue(orderId);
            saga.expireOverdue();
        }
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
    }

    private static boolean accepted(Runnable intervention) {
        try {
            intervention.run();
            return true;
        } catch (InterventionRefusedException ex) {
            return false;
        }
    }

    /** Releases both at the same instant to maximise contention. */
    private static List<Boolean> atOnce(Callable<Boolean> first, Callable<Boolean> second) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<Boolean>> futures = Stream.of(first, second)
                    .map(call -> pool.submit(() -> {
                        start.await(10, TimeUnit.SECONDS);
                        return call.call();
                    }))
                    .toList();
            return List.of(futures.getFirst().get(60, TimeUnit.SECONDS), futures.getLast().get(60, TimeUnit.SECONDS));
        }
    }

    private void overdue(UUID orderId) {
        jdbc.update("UPDATE orders SET deadline_at = ? WHERE id = ? AND deadline_at IS NOT NULL", OffsetDateTime.now().minusSeconds(5), orderId);
    }

    private double transitionsTo(OrderStatus status) {
        return registry.counter("orders.saga.transitions", "to", status.name()).count();
    }

    private Order order(UUID id) {
        return repository.findById(id).orElseThrow();
    }

    private List<String> commands(UUID orderId) {
        return jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY id", String.class, orderId);
    }

    /** What was sent after the first {@code sent} commands. */
    private List<String> commandsAfter(UUID orderId, int sent) {
        List<String> all = commands(orderId);
        return all.subList(sent, all.size());
    }
}
