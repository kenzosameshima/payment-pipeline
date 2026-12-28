package com.example.orders.saga;

import com.example.messaging.MessagingTime;
import com.example.messaging.consumer.ProcessedMessages;
import com.example.orders.order.ChangeCause;
import com.example.orders.order.Intervention;
import com.example.orders.order.InterventionRefusedException;
import com.example.orders.order.InterventionRepository;
import com.example.orders.order.Order;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * The order saga: payment is authorized, stock is reserved, the payment is settled. When a step fails or never
 * answers, the steps already taken are undone.
 *
 * <pre>
 * AWAITING_PAYMENT --PaymentAuthorized--> AWAITING_STOCK --StockReserved--> AWAITING_SETTLEMENT --PaymentSettled--> CONFIRMED
 *      |                                       |                                  |
 *      +--PaymentDeclined--> REJECTED          +--StockReservationFailed--+       +--PaymentSettlementRejected--+
 *      +--timeout-----------------+            +--timeout-----------------+                                   |
 *                                 v                                        v                                   v
 *                              CANCELLING (void payment)       CANCELLING (void payment, release stock)  CANCELLING (both)
 *                                 | PaymentVoided / PaymentRefunded / StockReleased, each clearing its pending flag
 *                                 v
 *                             CANCELLED            (a compensation not confirmed after the retries, or a void or refund that
 *                                                   is refused: NEEDS_ATTENTION)
 *
 * CONFIRMED, or NEEDS_ATTENTION with the money taken --operator: refund--> CANCELLING (refund payment, release stock)
 * </pre>
 *
 * <b>Compensation.</b> A step is undone by a command that is idempotent by state and always answers, so it can be
 * retried until the saga hears. Settlement is different: it is the point of no return, because money moves. It is
 * never undone, only retried, and if it still is not confirmed after the retries the order goes to
 * NEEDS_ATTENTION instead of being compensated blindly; the settlement may have happened and the answer been lost.
 * A late PaymentSettled still resolves such an order to CONFIRMED.
 *
 * <b>The money.</b> The order remembers whether the payment service has said that the money was taken. From then on a void is
 * not enough: only a refund undoes the payment. A refund is asked for by an operator, never by the saga, and is a compensation
 * like the others. A payment has a void or a refund pending, never both.
 *
 * <b>Operators.</b> An order in NEEDS_ATTENTION can be retried (back to CANCELLING if a compensation is pending, else to
 * AWAITING_SETTLEMENT), confirmed by hand, refunded if its money was taken, or cancelled. Cancelling undoes it first and closes it
 * at once only when nothing more can be learned about its payment, so no order is closed while its customer may still be charged
 * without anybody knowing. A CONFIRMED order can be refunded too. Each intervention is recorded.
 *
 * <b>The right payment.</b> An authorization for another amount or currency than the order's is voided, and a
 * settlement of another payment or amount goes to NEEDS_ATTENTION: neither ever confirms the order. Nor does a refund of
 * another payment or amount cancel it.
 *
 * <b>Exactly once.</b> Every event is claimed by its id in the transaction that applies it, so a redelivery does
 * nothing. The order's row is locked while an event or a timeout is applied, so the two cannot interleave. An event
 * that does not fit the order's current state (a late answer to a step that was already abandoned) is ignored.
 */
@Service
public class OrderSaga {

    public enum Outcome {
        APPLIED,
        /** This exact event was applied before; nothing changed. */
        DUPLICATE,
        /** The event does not fit the order's state now (late, repeated or for an abandoned step); nothing changed. */
        IGNORED_STALE,
        /** No such order here. */
        IGNORED_UNKNOWN_ORDER
    }

    private static final Logger log = LoggerFactory.getLogger(OrderSaga.class);

    private static final int MAX_REASON_LENGTH = 500;

    /** The payment service's words for a payment whose money is only held, was taken, and was given back. */
    private static final String AUTHORIZED = "AUTHORIZED";
    private static final String SETTLED = "SETTLED";
    private static final String REFUNDED = "REFUNDED";

    private final OrderRepository orders;
    private final InterventionRepository interventions;
    private final ChangeCause cause;
    private final ProcessedMessages processedMessages;
    private final SagaCommands commands;
    private final SagaProperties properties;
    private final SagaMetrics metrics;

    public OrderSaga(OrderRepository orders,
                     InterventionRepository interventions,
                     ChangeCause cause,
                     ProcessedMessages processedMessages,
                     SagaCommands commands,
                     SagaProperties properties,
                     SagaMetrics metrics) {
        this.orders = orders;
        this.interventions = interventions;
        this.cause = cause;
        this.processedMessages = processedMessages;
        this.commands = commands;
        this.properties = properties;
        this.metrics = metrics;
    }

    // ---- events ----------------------------------------------------------------------------------------------

    @Transactional
    public Outcome on(SagaEvent event) {
        if (!processedMessages.claim(event.eventId())) {
            return Outcome.DUPLICATE;
        }
        Order order = orders.lockById(event.orderId()).orElse(null);
        if (order == null) {
            return Outcome.IGNORED_UNKNOWN_ORDER;
        }

        cause.is(event.type().name(), event.eventId(), null);
        OffsetDateTime now = MessagingTime.now();
        boolean applied = switch (event.type()) {
            case PAYMENT_AUTHORIZED -> paymentAuthorized(order, event, now);
            case PAYMENT_DECLINED -> paymentDeclined(order, event);
            case STOCK_RESERVED -> stockReserved(order, now);
            case STOCK_RESERVATION_FAILED -> stockReservationFailed(order, event, now);
            case PAYMENT_SETTLED -> paymentSettled(order, event);
            case PAYMENT_SETTLEMENT_REJECTED -> paymentSettlementRejected(order, event, now);
            case PAYMENT_VOIDED -> paymentVoided(order);
            case PAYMENT_VOID_REJECTED -> paymentVoidRejected(order, event);
            case PAYMENT_REFUNDED -> paymentRefunded(order, event);
            case PAYMENT_REFUND_REJECTED -> paymentRefundRejected(order, event);
            case STOCK_RELEASED -> stockReleased(order);
        };

        if (!applied) {
            log.info("Ignored {} for order {} in {}: it does not fit the order's state", event.type(), order.id(), order.status());
            return Outcome.IGNORED_STALE;
        }
        order.setUpdatedAt(now);
        orders.update(order);
        return Outcome.APPLIED;
    }

    private boolean paymentAuthorized(Order order, SagaEvent event, OffsetDateTime now) {
        if (order.status() != OrderStatus.AWAITING_PAYMENT) {
            return false;
        }
        order.setPaymentId(event.paymentId());
        if (!isForTheOrdersAmount(order, event)) {
            startCancelling(order, "The payment was authorized for " + money(event.amount(), event.currency())
                    + ", but the order is for " + money(order.amount(), order.currency()), false, now);
            return true;
        }
        waitFor(order, OrderStatus.AWAITING_STOCK, properties.timeouts().stock(), now);
        commands.reserveStock(order, orders.items(order.id()));
        return true;
    }

    private boolean paymentDeclined(Order order, SagaEvent event) {
        if (order.status() != OrderStatus.AWAITING_PAYMENT) {
            return false;
        }
        order.setFailureReason(limit(event.reason() == null ? "The payment was declined" : event.reason()));
        finish(order, OrderStatus.REJECTED);
        return true;
    }

    private boolean stockReserved(Order order, OffsetDateTime now) {
        if (order.status() != OrderStatus.AWAITING_STOCK) {
            return false;
        }
        waitFor(order, OrderStatus.AWAITING_SETTLEMENT, properties.timeouts().settlement(), now);
        commands.settlePayment(order);
        return true;
    }

    private boolean stockReservationFailed(Order order, SagaEvent event, OffsetDateTime now) {
        if (order.status() != OrderStatus.AWAITING_STOCK) {
            return false;
        }
        // Nothing is held, so only the payment authorization needs undoing.
        startCancelling(order, event.reason() == null ? "Stock could not be reserved" : event.reason(), false, now);
        return true;
    }

    private boolean paymentSettled(Order order, SagaEvent event) {
        boolean waiting = order.status() == OrderStatus.AWAITING_SETTLEMENT;
        if (!waiting && !cancelling(order)) {
            return false;
        }
        learnPaymentId(order, event);
        boolean known = order.paymentTaken();
        if (!isTheOrdersPayment(order, event)) {
            // Money moved, but not the money this order is owed: neither confirming nor undoing it is right.
            if (known && !waiting) {
                return false;
            }
            moneyTaken(order);
            needsAttention(order, "Payment " + event.paymentId() + " was settled for " + money(event.amount(), event.currency())
                    + ", but the order expects payment " + order.paymentId() + " of " + money(order.amount(), order.currency()));
            return true;
        }
        if (compensationPending(order)) {
            // Too late to confirm an order that is being undone, but from now on it takes a refund to undo it.
            moneyTaken(order);
            return !known;
        }
        // Waited for, or late: the saga had given up on the settlement without undoing anything.
        moneyTaken(order);
        order.setFailureReason(null);
        finish(order, OrderStatus.CONFIRMED);
        return true;
    }

    private boolean paymentSettlementRejected(Order order, SagaEvent event, OffsetDateTime now) {
        if (order.status() != OrderStatus.AWAITING_SETTLEMENT) {
            return false;
        }
        startCancelling(order, "The payment could not be settled: " + why(event), true, now);
        return true;
    }

    private boolean paymentVoided(Order order) {
        // Money that was taken is not given back by a void, whatever this answer says.
        if (!cancelling(order) || !order.voidPaymentPending() || order.paymentTaken()) {
            return false;
        }
        order.setVoidPaymentPending(false);
        order.setPaymentUndoFailed(false);
        resolveIfDone(order);
        return true;
    }

    /** The money is back, which undoes the payment whether that was waited for or a void was. */
    private boolean paymentRefunded(Order order, SagaEvent event) {
        if (!cancelling(order) || !order.voidPaymentPending() && !order.refundPaymentPending()) {
            return false;
        }
        order.setVoidPaymentPending(false);
        order.setRefundPaymentPending(true);
        if (!isTheOrdersPayment(order, event)) {
            // Answered, but not with the refund this order needs. A person has to look; asking again repeats the answer.
            order.setPaymentUndoFailed(true);
            needsAttention(order, "Payment " + event.paymentId() + " was refunded for " + money(event.amount(), event.currency())
                    + ", but the order expects payment " + order.paymentId() + " of " + money(order.amount(), order.currency()));
            return true;
        }
        order.setRefundPaymentPending(false);
        order.setPaymentUndoFailed(false);
        order.setPaymentTaken(true);
        resolveIfDone(order);
        return true;
    }

    private boolean paymentRefundRejected(Order order, SagaEvent event) {
        if (!cancelling(order) || !order.refundPaymentPending()) {
            return false;
        }
        if (SETTLED.equals(event.paymentStatus())) {
            order.setPaymentUndoFailed(true);
            needsAttention(order, "The payment could not be refunded: " + why(event));
            return true;
        }
        // There was nothing to refund, but that does not mean the customer is not charged: an order that was confirmed by hand may
        // have a settlement still on its way. A void waits for that and says how it went.
        order.setRefundPaymentPending(false);
        order.setVoidPaymentPending(true);
        order.setPaymentTaken(false);
        order.setPaymentUndoFailed(false);
        needsAttention(order, "The payment could not be refunded and must be voided: " + why(event));
        return true;
    }

    private boolean stockReleased(Order order) {
        if (!cancelling(order) || !order.releaseStockPending()) {
            return false;
        }
        order.setReleaseStockPending(false);
        resolveIfDone(order);
        return true;
    }

    private boolean paymentVoidRejected(Order order, SagaEvent event) {
        if (!cancelling(order) || !order.voidPaymentPending()) {
            return false;
        }
        learnPaymentId(order, event);
        if (REFUNDED.equals(event.paymentStatus())) {
            return paymentRefunded(order, event);
        }
        if (SETTLED.equals(event.paymentStatus())) {
            moneyTaken(order);
        }
        // Only held: a payment whose void was asked for is never settled afterwards, so the refusal is all there is to wait for.
        order.setPaymentUndoFailed(AUTHORIZED.equals(event.paymentStatus()));
        needsAttention(order, "The payment could not be voided" + (order.paymentTaken() ? " and must be refunded" : "") + ": " + why(event));
        return true;
    }

    // ---- timeouts --------------------------------------------------------------------------------------------

    /**
     * Handles the orders whose wait has run past its deadline, and returns how many it handled. Safe to run on
     * several instances at once: an order another transaction holds is left for the next scan.
     */
    @Transactional
    public int expireOverdue() {
        OffsetDateTime now = MessagingTime.now();
        List<Order> overdue = orders.lockOverdue(now, properties.timeoutBatchSize());
        if (!overdue.isEmpty()) {
            cause.is("TIMEOUT", null, null);
        }
        for (Order order : overdue) {
            metrics.timedOut(order.status());
            timedOut(order, now);
            order.setUpdatedAt(now);
            orders.update(order);
        }
        return overdue.size();
    }

    private void timedOut(Order order, OffsetDateTime now) {
        log.warn("Order {} timed out in {} (attempt {})", order.id(), order.status(), order.attempts());
        switch (order.status()) {
            // Not retried: whether the participant did the step or not is unknown, so undo it. The commands of one
            // order are applied in the order they were sent, so the undoing follows the step it undoes.
            case AWAITING_PAYMENT -> startCancelling(order, "Payment authorization timed out", false, now);
            case AWAITING_STOCK -> startCancelling(order, "Stock reservation timed out", true, now);
            // Retried: the settlement may have happened, so it is asked again, never undone.
            case AWAITING_SETTLEMENT -> {
                if (exhausted(order)) {
                    needsAttention(order, "The settlement was not confirmed after " + (properties.maxRetries() + 1) + " attempts");
                } else {
                    order.setAttempts(order.attempts() + 1);
                    order.setDeadlineAt(now.plus(properties.timeouts().settlement()));
                    commands.settlePayment(order);
                }
            }
            case CANCELLING -> {
                if (exhausted(order)) {
                    needsAttention(order, "The cancellation was not confirmed after " + (properties.maxRetries() + 1) + " attempts; still pending: " + pending(order));
                } else {
                    order.setAttempts(order.attempts() + 1);
                    order.setDeadlineAt(now.plus(properties.timeouts().compensation()));
                    sendPendingCompensations(order);
                }
            }
            default -> {
                // Not waiting: no deadline should be set. Clear it so the scan never sees the order again.
                order.setDeadlineAt(null);
            }
        }
    }

    // ---- operators -------------------------------------------------------------------------------------------

    /**
     * Asks again for what was left unanswered: the pending compensations, or else the settlement. The participants are
     * idempotent by state, so asking for something that did happen only repeats its answer. From here the order goes on
     * like any other: an answer finishes it, and the timeouts bring it back to NEEDS_ATTENTION if there is none.
     *
     * @throws InterventionRefusedException if the order does not need attention, or needs a refund instead
     */
    @Transactional
    public void retry(UUID orderId, String operator, String note) {
        OffsetDateTime now = MessagingTime.now();
        Order order = lockNeedingAttention(orderId);
        if (order.voidPaymentPending() && order.paymentTaken()) {
            throw new InterventionRefusedException("The payment was taken, so asking for the void again does not give it back; refund it");
        }
        if (compensationPending(order)) {
            order.setPaymentUndoFailed(false);
            waitFor(order, OrderStatus.CANCELLING, properties.timeouts().compensation(), now);
            sendPendingCompensations(order);
        } else {
            waitFor(order, OrderStatus.AWAITING_SETTLEMENT, properties.timeouts().settlement(), now);
            commands.settlePayment(order);
        }
        saveIntervention(order, OrderStatus.NEEDS_ATTENTION, Intervention.Action.RETRY, operator, note, now);
    }

    /**
     * Ends the order as CONFIRMED or CANCELLED because a person has decided so. A closed order ignores every later answer.
     *
     * CONFIRMED is refused while a compensation is pending. An order needs attention with none pending only if its undoing
     * never began (once all are confirmed it is CANCELLED), so its stock is still held and its payment was not voided.
     *
     * CANCELLED with nothing pending undoes the order first, like any other cancellation: the settlement may have happened
     * or still happen, and only the answer to the void tells. If the money was taken the void is refused, and the order
     * needs attention again, for a refund.
     *
     * CANCELLED with a void that was never answered undoes the order again, for the same reason.
     *
     * CANCELLED closes the order at once only if nothing more can be learned about the payment: it was voided or refunded and
     * only the stock is missing, or undoing it was refused and the person has put it right outside the system. The stock is
     * released once more, held or not. Nobody waits for that answer, because a release cannot be refused.
     *
     * @throws InterventionRefusedException if the order does not need attention, cannot be confirmed, or has a payment to refund
     *                                      or a refund to ask for again
     */
    @Transactional
    public void resolve(UUID orderId, OrderStatus status, String operator, String note) {
        OffsetDateTime now = MessagingTime.now();
        Order order = lockNeedingAttention(orderId);
        switch (status) {
            case CONFIRMED -> {
                if (compensationPending(order)) {
                    throw new InterventionRefusedException("The order cannot be confirmed: it is being undone and its stock or payment may be gone. Still pending: "
                            + pending(order));
                }
                order.setFailureReason(null);
                finish(order, OrderStatus.CONFIRMED);
            }
            case CANCELLED -> {
                if (chargedAndNotRefunded(order)) {
                    throw new InterventionRefusedException("The order cannot be cancelled: its payment was taken; refund it");
                }
                boolean unanswered = !order.paymentUndoFailed();
                if (order.refundPaymentPending() && unanswered) {
                    throw new InterventionRefusedException("The order cannot be cancelled: its refund was asked for and never answered; retry it");
                }
                if (!compensationPending(order) || order.voidPaymentPending() && unanswered) {
                    startCancelling(order, joined(order.failureReason(), "Cancelled by an operator"), true, now);
                } else {
                    commands.releaseStock(order);
                    finish(order, OrderStatus.CANCELLED);
                }
            }
            default -> throw new IllegalArgumentException("An order cannot be resolved as " + status);
        }
        saveIntervention(order, OrderStatus.NEEDS_ATTENTION, Intervention.Action.RESOLVE, operator, note, now);
    }

    /**
     * Gives the money and the stock back, for an order whose money was taken. A refund is a compensation like the others: it is
     * sent again until it is answered, and the order is CANCELLED once both are confirmed.
     *
     * @throws InterventionRefusedException if there is no money to give back, or nobody knows
     */
    @Transactional
    public void refund(UUID orderId, String operator, String note) {
        OffsetDateTime now = MessagingTime.now();
        Order order = lock(orderId);
        OrderStatus before = order.status();
        requireMoneyToRefund(order);
        order.setVoidPaymentPending(false);
        order.setRefundPaymentPending(true);
        startUndoing(order, joined(order.failureReason(), "Refunded by an operator"), true, now);
        saveIntervention(order, before, Intervention.Action.REFUND, operator, note, now);
    }

    /** For an order that needs attention. If only the stock is still pending, the payment was undone: a taken one by a refund. */
    private static boolean chargedAndNotRefunded(Order order) {
        return order.paymentTaken() && (order.voidPaymentPending() || !compensationPending(order));
    }

    private static void requireMoneyToRefund(Order order) {
        if (order.status() == OrderStatus.CONFIRMED) {
            return;
        }
        if (order.status() != OrderStatus.NEEDS_ATTENTION) {
            throw new InterventionRefusedException("The order is " + order.status() + "; only a CONFIRMED order, or one in NEEDS_ATTENTION whose payment was taken, can be refunded");
        }
        if (order.refundPaymentPending()) {
            throw new InterventionRefusedException("A refund was already asked for and is not confirmed; retry the order to ask again");
        }
        if (order.releaseStockPending() && !order.voidPaymentPending()) {
            // Only the stock is missing, so the payment was undone before.
            throw new InterventionRefusedException(order.paymentTaken()
                    ? "The payment was already refunded; still pending: " + pending(order)
                    : "The payment was voided, so there is nothing to refund; still pending: " + pending(order));
        }
        if (!order.paymentTaken()) {
            throw new InterventionRefusedException("It is not known that the payment was taken, so it cannot be refunded; retry the order or resolve it as CANCELLED, and the answer will tell");
        }
    }

    /** The lock is what makes two operators, or an operator and a late event, take turns: the second sees what the first did. */
    private Order lock(UUID orderId) {
        return orders.lockById(orderId).orElseThrow(() -> new OrderNotFoundException(orderId));
    }

    private Order lockNeedingAttention(UUID orderId) {
        Order order = lock(orderId);
        if (order.status() != OrderStatus.NEEDS_ATTENTION) {
            throw new InterventionRefusedException("The order is " + order.status() + "; only an order in NEEDS_ATTENTION can be retried or resolved");
        }
        return order;
    }

    /** The record commits with the change, so neither exists without the other. */
    private void saveIntervention(Order order, OrderStatus before, Intervention.Action action, String operator, String note, OffsetDateTime now) {
        order.setUpdatedAt(now);
        cause.is(action.name(), null, operator);
        orders.update(order);
        interventions.add(order.id(), new Intervention(action, operator, note, before, order.status(), now));
        log.info("Order {} is {} after {} by an operator", order.id(), order.status(), action);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private void waitFor(Order order, OrderStatus status, Duration timeout, OffsetDateTime now) {
        order.setStatus(status);
        order.setDeadlineAt(now.plus(timeout));
        order.setAttempts(0);
        metrics.transitioned(status);
    }

    /** Undoes the steps taken so far. The payment always has to be voided; without a reservation there is no stock to release. */
    private void startCancelling(Order order, String reason, boolean releaseStock, OffsetDateTime now) {
        order.setVoidPaymentPending(true);
        startUndoing(order, reason, releaseStock, now);
    }

    private void startUndoing(Order order, String reason, boolean releaseStock, OffsetDateTime now) {
        order.setFailureReason(limit(reason));
        order.setReleaseStockPending(releaseStock);
        order.setPaymentUndoFailed(false);
        waitFor(order, OrderStatus.CANCELLING, properties.timeouts().compensation(), now);
        sendPendingCompensations(order);
    }

    private static boolean compensationPending(Order order) {
        return order.voidPaymentPending() || order.refundPaymentPending() || order.releaseStockPending();
    }

    private void sendPendingCompensations(Order order) {
        if (order.voidPaymentPending()) {
            commands.voidPayment(order);
        }
        if (order.refundPaymentPending()) {
            commands.refundPayment(order);
        }
        if (order.releaseStockPending()) {
            commands.releaseStock(order);
        }
    }

    /** From here on only a refund undoes the payment. If a void was confirmed before, that was wrong, and it is pending again. */
    private static void moneyTaken(Order order) {
        order.setPaymentTaken(true);
        if (order.releaseStockPending() && !order.refundPaymentPending()) {
            order.setVoidPaymentPending(true);
        }
    }

    /** An order that was given up before its authorization was answered does not know its payment yet. */
    private static void learnPaymentId(Order order, SagaEvent event) {
        if (order.paymentId() == null) {
            order.setPaymentId(event.paymentId());
        }
    }

    private static boolean isTheOrdersPayment(Order order, SagaEvent event) {
        return order.paymentId() != null && order.paymentId().equals(event.paymentId()) && isForTheOrdersAmount(order, event);
    }

    private static boolean isForTheOrdersAmount(Order order, SagaEvent event) {
        return event.amount() != null && order.amount().compareTo(event.amount()) == 0 && order.currency().equals(event.currency());
    }

    private static String money(BigDecimal amount, String currency) {
        return amount == null ? "an unknown amount" : amount.toPlainString() + " " + currency;
    }

    private static String why(SagaEvent event) {
        return event.reason() == null ? "unknown reason" : event.reason();
    }

    /** All compensations confirmed: the order is cancelled. */
    private void resolveIfDone(Order order) {
        if (!compensationPending(order)) {
            finish(order, OrderStatus.CANCELLED);
        }
    }

    private void finish(Order order, OrderStatus status) {
        order.setStatus(status);
        order.setDeadlineAt(null);
        order.setAttempts(0);
        metrics.transitioned(status);
        if (status == OrderStatus.CONFIRMED) {
            metrics.confirmed(Duration.between(order.createdAt(), MessagingTime.now()));
        }
    }

    private void needsAttention(Order order, String reason) {
        order.setFailureReason(joined(order.failureReason(), reason));
        order.setStatus(OrderStatus.NEEDS_ATTENTION);
        order.setDeadlineAt(null);
        metrics.transitioned(OrderStatus.NEEDS_ATTENTION);
        log.error("Order {} needs attention: {}", order.id(), order.failureReason());
    }

    /** A late acknowledgement is still welcome after the saga has given up, so an order can heal itself. */
    private static boolean cancelling(Order order) {
        return order.status() == OrderStatus.CANCELLING || order.status() == OrderStatus.NEEDS_ATTENTION;
    }

    private boolean exhausted(Order order) {
        return order.attempts() >= properties.maxRetries();
    }

    private static String pending(Order order) {
        StringBuilder pending = new StringBuilder();
        if (order.voidPaymentPending()) {
            pending.append(order.paymentTaken() ? "payment void (the money was taken and must be refunded)" : "payment void");
        }
        if (order.refundPaymentPending()) {
            pending.append("payment refund");
        }
        if (order.releaseStockPending()) {
            pending.append(pending.isEmpty() ? "" : ", ").append("stock release");
        }
        return pending.toString();
    }

    /**
     * Both reasons, each shortened if they do not fit: how it began, and what a person has to know now. After an operator's
     * retry the same thing can go wrong again; saying it once is enough.
     */
    private static String joined(String earlier, String added) {
        if (earlier == null) {
            return limit(added);
        }
        String shortened = limit(added, MAX_REASON_LENGTH / 2);
        if (earlier.contains(added) || earlier.contains(shortened)) {
            return earlier;
        }
        String both = earlier + "; " + added;
        return both.length() <= MAX_REASON_LENGTH ? both : limit(earlier, MAX_REASON_LENGTH - 2 - shortened.length()) + "; " + shortened;
    }

    private static String limit(String reason) {
        return limit(reason, MAX_REASON_LENGTH);
    }

    private static String limit(String reason, int length) {
        return reason.length() <= length ? reason : reason.substring(0, length - 1) + "…";
    }
}
