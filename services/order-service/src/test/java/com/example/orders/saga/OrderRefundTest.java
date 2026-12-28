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
import com.example.orders.saga.OrderSaga.Outcome;
import com.example.orders.support.Events;
import com.example.orders.support.PostgresTestConfig;
import com.example.orders.support.Prices;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Giving a customer their money back, against a real PostgreSQL. Nothing moves the order but the test: the events are
 * applied by hand, and deadlines are moved into the past instead of waited for.
 */
@SpringBootTest(properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false",
        "saga.max-retries=1"
})
@Import(PostgresTestConfig.class)
class OrderRefundTest {

    @Autowired
    private OrderService orders;

    @Autowired
    private OrderSaga saga;

    @Autowired
    private OrderRepository repository;

    @Autowired
    private InterventionRepository interventions;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setPrices() {
        Prices.set(jdbc, "WIDGET-1", "USD", "62.75");
    }

    // ---- a return ------------------------------------------------------------------------------------------------

    @Test
    void refundingAConfirmedOrderGivesBackTheMoneyAndTheStockAndCancelsItWhenBothAreConfirmed() {
        for (boolean stockFirst : new boolean[]{true, false}) {
            UUID orderId = confirmed();
            UUID paymentId = order(orderId).paymentId();
            int sent = commands(orderId).size();

            saga.refund(orderId, "olga", "the customer sent it back");

            Order refunding = order(orderId);
            assertThat(refunding.status()).isEqualTo(OrderStatus.CANCELLING);
            assertThat(refunding.refundPaymentPending() && refunding.releaseStockPending()).isTrue();
            assertThat(refunding.voidPaymentPending()).isFalse();
            assertThat(refunding.attempts()).isZero();
            assertThat(refunding.deadlineAt()).as("the answers are being waited for").isAfter(OffsetDateTime.now());
            assertThat(refunding.failureReason()).isEqualTo("Refunded by an operator");
            assertThat(commandsAfter(orderId, sent)).containsExactly("RefundPayment", "ReleaseStock");

            saga.on(stockFirst ? Events.stockReleased(orderId) : Events.paymentRefunded(orderId, paymentId));
            assertThat(order(orderId).status()).as("one confirmation is not enough").isEqualTo(OrderStatus.CANCELLING);
            saga.on(stockFirst ? Events.paymentRefunded(orderId, paymentId) : Events.stockReleased(orderId));

            assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(order(orderId).deadlineAt()).isNull();
            assertThat(interventions.findByOrder(orderId)).singleElement().satisfies(intervention -> {
                assertThat(intervention.action()).isEqualTo(Intervention.Action.REFUND);
                assertThat(intervention.operator()).isEqualTo("olga");
                assertThat(intervention.note()).isEqualTo("the customer sent it back");
                assertThat(intervention.statusBefore()).isEqualTo(OrderStatus.CONFIRMED);
                assertThat(intervention.statusAfter()).isEqualTo(OrderStatus.CANCELLING);
            });
        }
    }

    // ---- an order that needs attention ------------------------------------------------------------------------------

    @Test
    void anOrderWhosePaymentCouldNotBeVoidedBecauseItWasTakenIsRefunded() {
        UUID orderId = paidButUndone();
        String reason = order(orderId).failureReason();
        int sent = commands(orderId).size();

        saga.refund(orderId, "olga", "the customer was charged");

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(order(orderId).failureReason()).as("what went wrong before is not lost").isEqualTo(reason + "; Refunded by an operator");
        assertThat(order(orderId).voidPaymentPending()).as("the refund takes the place of the void").isFalse();
        assertThat(commandsAfter(orderId, sent)).containsExactly("RefundPayment", "ReleaseStock");
        assertThat(interventions.findByOrder(orderId)).singleElement()
                .extracting(Intervention::statusBefore).isEqualTo(OrderStatus.NEEDS_ATTENTION);

        saga.on(Events.paymentRefunded(orderId, order(orderId).paymentId()));
        saga.on(Events.stockReleased(orderId));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void aSettlementOfTheWrongAmountIsKnownToBeTakenSoItCanBeRefunded() {
        UUID orderId = settling();
        saga.on(Events.paymentSettled(orderId, order(orderId).paymentId(), new BigDecimal("0.0100"), "USD"));

        saga.refund(orderId, "olga", "the wrong amount was taken");

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
    }

    @Test
    void aLongStoryIsShortenedAndStillSaysTheOrderWasRefunded() {
        UUID orderId = settling();
        saga.on(Events.paymentSettlementRejected(orderId, "r".repeat(600)));
        saga.on(Events.paymentVoidRejected(orderId, "SETTLED", "too late"));

        saga.refund(orderId, "olga", "the customer was charged");

        assertThat(order(orderId).failureReason()).hasSize(500).startsWith("The payment could not be settled: rrr").endsWith("…; Refunded by an operator");
    }

    @Test
    void anOrderWhoseMoneyIsNotKnownToBeTakenIsNotRefundedAndTheAnswerSaysWhatToDo() {
        UUID voidRefused = undoing();
        saga.on(Events.paymentVoidRejected(voidRefused, "AUTHORIZED", "refused"));
        UUID voided = undoing();
        saga.on(Events.paymentVoided(voided));
        timeOutUntilAttentionIsNeeded(voided);

        assertThatRefundIsRefused(settlementUnanswered(), "not known");
        assertThatRefundIsRefused(voidUnanswered(), "not known");
        assertThatRefundIsRefused(voidRefused, "not known");
        assertThatRefundIsRefused(voided, "nothing to refund");
    }

    @Test
    void anOrderThatIsStillGoingOnOrWasNeverPaidIsNotRefunded() {
        UUID rejected = placed();
        saga.on(Events.paymentDeclined(rejected, "no"));
        UUID cancelled = undoing();
        saga.on(Events.paymentVoided(cancelled));
        saga.on(Events.stockReleased(cancelled));

        assertThatRefundIsRefused(placed(), "AWAITING_PAYMENT");
        assertThatRefundIsRefused(settling(), "AWAITING_SETTLEMENT");
        assertThatRefundIsRefused(undoing(), "CANCELLING");
        assertThatRefundIsRefused(rejected, "REJECTED");
        assertThatRefundIsRefused(cancelled, "CANCELLED");
    }

    @Test
    void anOrderIsNotRefundedTwice() {
        UUID refunding = confirmed();
        saga.refund(refunding, "olga", "returned");
        UUID unanswered = refundUnanswered();
        UUID refunded = confirmed();
        saga.refund(refunded, "olga", "returned");
        saga.on(Events.paymentRefunded(refunded, order(refunded).paymentId()));
        timeOutUntilAttentionIsNeeded(refunded);

        assertThatRefundIsRefused(refunding, "CANCELLING");
        assertThatRefundIsRefused(unanswered, "retry");
        assertThatRefundIsRefused(refunded, "already refunded");
    }

    // ---- the answers -----------------------------------------------------------------------------------------------

    @Test
    void aRefusedRefundNeedsAPersonAndTheStockIsStillTracked() {
        UUID orderId = confirmed();
        saga.refund(orderId, "olga", "returned");

        assertThat(saga.on(Events.paymentRefundRejected(orderId, "SETTLED", "The provider no longer refunds it"))).isEqualTo(Outcome.APPLIED);

        Order refused = order(orderId);
        assertThat(refused.status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(refused.failureReason()).startsWith("Refunded by an operator").contains("could not be refunded: The provider no longer refunds it");
        assertThat(refused.deadlineAt()).as("automation has stopped").isNull();
        assertThat(refused.refundPaymentPending() && refused.releaseStockPending()).isTrue();

        assertThat(saga.on(Events.stockReleased(orderId))).isEqualTo(Outcome.APPLIED);
        assertThat(order(orderId).status()).as("the money is not back").isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(order(orderId).releaseStockPending()).isFalse();
    }

    @Test
    void aRefusedRefundCanBeRetriedAndSucceed() {
        UUID orderId = confirmed();
        saga.refund(orderId, "olga", "returned");
        saga.on(Events.paymentRefundRejected(orderId, "SETTLED", "refused"));
        saga.on(Events.stockReleased(orderId));
        int sent = commands(orderId).size();

        saga.retry(orderId, "olga", "the provider has lifted the block");

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(commandsAfter(orderId, sent)).as("the stock is back already").containsExactly("RefundPayment");
        saga.on(Events.paymentRefunded(orderId, order(orderId).paymentId()));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void aRefundOfAnotherPaymentOrAmountNeedsAPersonInsteadOfFinishingTheOrder() {
        for (boolean otherPayment : new boolean[]{true, false}) {
            UUID orderId = confirmed();
            UUID paymentId = order(orderId).paymentId();
            saga.refund(orderId, "olga", "returned");
            SagaEvent wrong = otherPayment
                    ? Events.paymentRefunded(orderId, UUID.randomUUID())
                    : Events.paymentRefunded(orderId, paymentId, new BigDecimal("0.0100"), "USD");

            assertThat(saga.on(wrong)).isEqualTo(Outcome.APPLIED);
            saga.on(Events.stockReleased(orderId));

            assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
            assertThat(order(orderId).refundPaymentPending()).isTrue();
            assertThat(order(orderId).failureReason()).contains(wrong.paymentId().toString()).contains(wrong.amount().toPlainString()).contains("125.5000 USD");

            saga.on(Events.paymentRefunded(orderId, paymentId));
            assertThat(order(orderId).status()).as("the right one does").isEqualTo(OrderStatus.CANCELLED);
        }
    }

    /**
     * An order confirmed by hand although its settlement had not been answered. The refund finds that the money was not taken, but
     * the settlement can still go through, so what has to be undone is the authorization.
     */
    @Test
    void aRefundRefusedBecauseTheMoneyIsNotTakenYetLeavesAVoidPending() {
        UUID orderId = settlementUnanswered();
        UUID paymentId = order(orderId).paymentId();
        saga.resolve(orderId, OrderStatus.CONFIRMED, "olga", "looks fine");
        saga.refund(orderId, "olga", "returned");

        saga.on(Events.paymentRefundRejected(orderId, "AUTHORIZED", "The payment is AUTHORIZED; only SETTLED payments can be refunded"));

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(order(orderId).voidPaymentPending()).isTrue();
        assertThat(order(orderId).refundPaymentPending()).isFalse();
        int sent = commands(orderId).size();
        saga.retry(orderId, "olga", "void it");
        assertThat(commandsAfter(orderId, sent)).containsExactly("VoidPayment", "ReleaseStock");

        saga.on(Events.paymentSettled(orderId, paymentId));
        saga.on(Events.paymentVoidRejected(orderId, "SETTLED", "The payment is already SETTLED and cannot be voided"));
        saga.refund(orderId, "olga", "now it was taken");
        saga.on(Events.paymentRefunded(orderId, paymentId));
        saga.on(Events.stockReleased(orderId));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    /** The money is back, so the refused void has nothing left to undo: it is not "money taken". */
    @Test
    void aVoidRefusedBecauseThePaymentIsRefundedCountsAsUndone() {
        UUID orderId = voidUnanswered();
        UUID paymentId = order(orderId).paymentId();
        String reason = order(orderId).failureReason();

        assertThat(saga.on(Events.paymentVoidRejected(orderId, paymentId, "REFUNDED", "The payment is already REFUNDED and cannot be voided")))
                .isEqualTo(Outcome.APPLIED);

        assertThat(order(orderId).voidPaymentPending()).isFalse();
        assertThat(order(orderId).failureReason()).isEqualTo(reason);
        assertThatRefundIsRefused(orderId, "already refunded");
        saga.on(Events.stockReleased(orderId));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void aVoidRefusedBecauseAnotherPaymentIsRefundedNeedsAPerson() {
        UUID orderId = undoing();
        UUID another = UUID.randomUUID();

        saga.on(Events.paymentVoidRejected(orderId, another, "REFUNDED", "The payment is already REFUNDED and cannot be voided"));
        saga.on(Events.stockReleased(orderId));

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(order(orderId).failureReason()).contains(another.toString());
    }

    /** The authorization was answered after the order had been given up, so the order never heard of its payment. */
    @Test
    void anOrderThatNeverHeardOfItsPaymentLearnsWhichItIsFromTheRefusedVoid() {
        UUID orderId = placed();
        overdue(orderId);
        saga.expireOverdue();
        UUID paymentId = UUID.randomUUID();
        saga.on(Events.paymentVoidRejected(orderId, paymentId, "SETTLED", "The payment is already SETTLED and cannot be voided"));

        saga.refund(orderId, "olga", "the customer was charged");
        saga.on(Events.paymentRefunded(orderId, paymentId));
        saga.on(Events.stockReleased(orderId));

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(order(orderId).paymentId()).isEqualTo(paymentId);
    }

    /** The first refund came before the settlement was answered, and was refused. The second, sent when nobody had heard, came after. */
    @Test
    void aRefundConfirmedAfterAnEarlierOneFoundNothingToRefundCounts() {
        UUID orderId = settlementUnanswered();
        UUID paymentId = order(orderId).paymentId();
        saga.resolve(orderId, OrderStatus.CONFIRMED, "olga", "looks fine");
        saga.refund(orderId, "olga", "returned");
        overdue(orderId);
        saga.expireOverdue();

        saga.on(Events.paymentRefundRejected(orderId, "AUTHORIZED", "only SETTLED payments can be refunded"));
        saga.on(Events.paymentSettled(orderId, paymentId));
        assertThat(saga.on(Events.paymentRefunded(orderId, paymentId))).isEqualTo(Outcome.APPLIED);
        saga.on(Events.stockReleased(orderId));

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    // ---- no answer, late answers, repeated answers -----------------------------------------------------------------

    @Test
    void aRefundThatIsNotAnsweredIsSentAgainThenNeedsAPersonWhoCanRetryIt() {
        UUID orderId = confirmed();
        saga.refund(orderId, "olga", "returned");
        saga.on(Events.stockReleased(orderId));
        int sent = commands(orderId).size();

        overdue(orderId);
        saga.expireOverdue();
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(commandsAfter(orderId, sent)).as("the release was confirmed").containsExactly("RefundPayment");
        overdue(orderId);
        saga.expireOverdue();

        Order stuck = order(orderId);
        assertThat(stuck.status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(stuck.refundPaymentPending()).isTrue();
        assertThat(stuck.failureReason()).contains("Refunded by an operator").endsWith("still pending: payment refund");

        saga.retry(orderId, "olga", "the payment service is back");
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(order(orderId).attempts()).isZero();
        assertThat(commandsAfter(orderId, sent)).containsExactly("RefundPayment", "RefundPayment");
        saga.on(Events.paymentRefunded(orderId, stuck.paymentId()));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void aRefundConfirmedAfterTheSagaGaveUpStillFinishesTheOrder() {
        UUID orderId = refundUnanswered();

        saga.on(Events.paymentRefunded(orderId, order(orderId).paymentId()));
        assertThat(order(orderId).status()).as("one of two confirmed").isEqualTo(OrderStatus.NEEDS_ATTENTION);
        saga.on(Events.stockReleased(orderId));

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void anAnswerThatNobodyIsWaitingForChangesNothing() {
        UUID confirmed = confirmed();
        UUID refunded = confirmed();
        saga.refund(refunded, "olga", "returned");
        SagaEvent answer = Events.paymentRefunded(refunded, order(refunded).paymentId());
        saga.on(answer);
        assertThat(saga.on(answer)).isEqualTo(Outcome.DUPLICATE);
        saga.on(Events.stockReleased(refunded));
        UUID onlyStockLeft = confirmed();
        saga.refund(onlyStockLeft, "olga", "returned");
        saga.on(Events.paymentRefunded(onlyStockLeft, order(onlyStockLeft).paymentId()));

        for (UUID orderId : List.of(confirmed, refunded, onlyStockLeft)) {
            Order before = order(orderId);
            int sent = commands(orderId).size();
            for (SagaEvent late : List.of(
                    Events.paymentRefunded(orderId, before.paymentId()),
                    Events.paymentRefunded(orderId, UUID.randomUUID()),
                    Events.paymentRefundRejected(orderId, "SETTLED", "refused"),
                    Events.paymentRefundRejected(orderId, "AUTHORIZED", "refused"))) {
                assertThat(saga.on(late)).as(late.type() + " in " + before.status()).isEqualTo(Outcome.IGNORED_STALE);
            }
            assertThat(order(orderId)).usingRecursiveComparison().isEqualTo(before);
            assertThat(commandsAfter(orderId, sent)).isEmpty();
        }
        for (UUID orderId : List.of(refunded, onlyStockLeft)) {
            assertThat(saga.on(Events.paymentSettled(orderId, order(orderId).paymentId()))).as("it was settled before it was refunded").isEqualTo(Outcome.IGNORED_STALE);
            assertThat(saga.on(Events.paymentVoidRejected(orderId, "SETTLED", "too late"))).isEqualTo(Outcome.IGNORED_STALE);
        }
    }

    // ---- at the same time ----------------------------------------------------------------------------------------

    @Test
    void twoOperatorsRefundingAtOnceSendOneRefund() throws Exception {
        for (int round = 0; round < 8; round++) {
            UUID orderId = round % 2 == 0 ? confirmed() : paidButUndone();
            CyclicBarrier start = new CyclicBarrier(2);
            List<Boolean> accepted;
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                List<Future<Boolean>> refunds = Stream.of("olga", "otto").map(operator -> pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        saga.refund(orderId, operator, "returned");
                        return true;
                    } catch (InterventionRefusedException ex) {
                        return false;
                    }
                })).toList();
                accepted = List.of(refunds.getFirst().get(60, TimeUnit.SECONDS), refunds.getLast().get(60, TimeUnit.SECONDS));
            }

            assertThat(accepted).as("round " + round).containsExactlyInAnyOrder(true, false);
            assertThat(commands(orderId)).containsOnlyOnce("RefundPayment");
            assertThat(interventions.findByOrder(orderId)).hasSize(1);
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private UUID placed() {
        CreateOrderRequest request = new CreateOrderRequest(List.of(new ItemRequest("WIDGET-1", 2)), new BigDecimal("125.50"), "USD");
        return orders.place(new Caller("alice", Set.of()), request, "key-" + UUID.randomUUID()).id();
    }

    /** Authorized and stocked, waiting for the settlement. */
    private UUID settling() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        saga.on(Events.stockReserved(orderId));
        return orderId;
    }

    private UUID confirmed() {
        UUID orderId = settling();
        saga.on(Events.paymentSettled(orderId, order(orderId).paymentId()));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CONFIRMED);
        return orderId;
    }

    /** A refused settlement: both the payment and the stock are being undone. */
    private UUID undoing() {
        UUID orderId = settling();
        saga.on(Events.paymentSettlementRejected(orderId, "refused"));
        return orderId;
    }

    /** The settlement had happened after all, so the void was refused. */
    private UUID paidButUndone() {
        UUID orderId = undoing();
        saga.on(Events.paymentVoidRejected(orderId, "SETTLED", "The payment is already SETTLED and cannot be voided"));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        return orderId;
    }

    private UUID settlementUnanswered() {
        UUID orderId = settling();
        timeOutUntilAttentionIsNeeded(orderId);
        return orderId;
    }

    private UUID voidUnanswered() {
        UUID orderId = undoing();
        timeOutUntilAttentionIsNeeded(orderId);
        return orderId;
    }

    private UUID refundUnanswered() {
        UUID orderId = confirmed();
        saga.refund(orderId, "olga", "returned");
        timeOutUntilAttentionIsNeeded(orderId);
        return orderId;
    }

    /** One wait and one retry (saga.max-retries=1), neither answered. */
    private void timeOutUntilAttentionIsNeeded(UUID orderId) {
        for (int attempt = 0; attempt < 2; attempt++) {
            overdue(orderId);
            saga.expireOverdue();
        }
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
    }

    private void overdue(UUID orderId) {
        jdbc.update("UPDATE orders SET deadline_at = ? WHERE id = ? AND deadline_at IS NOT NULL", OffsetDateTime.now().minusSeconds(5), orderId);
    }

    private void assertThatRefundIsRefused(UUID orderId, String why) {
        Order before = order(orderId);
        int sent = commands(orderId).size();
        int recorded = interventions.findByOrder(orderId).size();
        assertThatThrownBy(() -> saga.refund(orderId, "otto", "refund it"))
                .isInstanceOf(InterventionRefusedException.class).hasMessageContaining(why);
        assertThat(order(orderId)).usingRecursiveComparison().isEqualTo(before);
        assertThat(commandsAfter(orderId, sent)).isEmpty();
        assertThat(interventions.findByOrder(orderId)).hasSize(recorded);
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
