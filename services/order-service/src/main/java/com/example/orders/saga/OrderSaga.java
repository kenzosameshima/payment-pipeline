package com.example.orders.saga;

import com.example.messaging.MessagingTime;
import com.example.messaging.consumer.ProcessedMessages;
import com.example.orders.order.Order;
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
 *                                 | PaymentVoided / StockReleased, each clearing its pending flag
 *                                 v
 *                             CANCELLED            (a compensation not confirmed after the retries, or a void of a payment
 *                                                   that is already settled: NEEDS_ATTENTION)
 * </pre>
 *
 * <b>Compensation.</b> A step is undone by a command that is idempotent by state and always answers, so it can be
 * retried until the saga hears. Settlement is different: it is the point of no return, because money moves. It is
 * never undone, only retried, and if it still is not confirmed after the retries the order goes to
 * NEEDS_ATTENTION instead of being compensated blindly; the settlement may have happened and the answer been lost.
 * A late PaymentSettled still resolves such an order to CONFIRMED.
 *
 * <b>The right payment.</b> An authorization for another amount or currency than the order's is voided, and a
 * settlement of another payment or amount goes to NEEDS_ATTENTION: neither ever confirms the order.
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

    private final OrderRepository orders;
    private final ProcessedMessages processedMessages;
    private final SagaCommands commands;
    private final SagaProperties properties;
    private final SagaMetrics metrics;

    public OrderSaga(OrderRepository orders,
                     ProcessedMessages processedMessages,
                     SagaCommands commands,
                     SagaProperties properties,
                     SagaMetrics metrics) {
        this.orders = orders;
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
                    + ", but the order is for " + money(order.amount(), order.currency()), true, false, now);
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
        startCancelling(order, event.reason() == null ? "Stock could not be reserved" : event.reason(), true, false, now);
        return true;
    }

    private boolean paymentSettled(Order order, SagaEvent event) {
        boolean waiting = order.status() == OrderStatus.AWAITING_SETTLEMENT;
        // The saga gave up waiting for a settlement it could not confirm, and the confirmation turned up late. That is
        // only the case when nothing is being undone: if compensation is pending, the order is being cancelled.
        boolean lateConfirmation = order.status() == OrderStatus.NEEDS_ATTENTION
                && !order.voidPaymentPending() && !order.releaseStockPending();
        if (!waiting && !lateConfirmation) {
            return false;
        }
        if (!event.paymentId().equals(order.paymentId()) || !isForTheOrdersAmount(order, event)) {
            // Money moved, but not the money this order is owed: neither confirming nor undoing it is right.
            if (lateConfirmation) {
                return false;
            }
            needsAttention(order, "Payment " + event.paymentId() + " was settled for " + money(event.amount(), event.currency())
                    + ", but the order expects payment " + order.paymentId() + " of " + money(order.amount(), order.currency()));
            return true;
        }
        order.setFailureReason(null);
        finish(order, OrderStatus.CONFIRMED);
        return true;
    }

    private boolean paymentSettlementRejected(Order order, SagaEvent event, OffsetDateTime now) {
        if (order.status() != OrderStatus.AWAITING_SETTLEMENT) {
            return false;
        }
        String why = event.reason() == null ? "unknown reason" : event.reason();
        startCancelling(order, "The payment could not be settled: " + why, true, true, now);
        return true;
    }

    private boolean paymentVoided(Order order) {
        if (!cancelling(order) || !order.voidPaymentPending()) {
            return false;
        }
        order.setVoidPaymentPending(false);
        resolveIfDone(order);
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
        needsAttention(order, "The payment could not be voided and must be refunded: " + (event.reason() == null ? "unknown reason" : event.reason()));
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
            case AWAITING_PAYMENT -> startCancelling(order, "Payment authorization timed out", true, false, now);
            case AWAITING_STOCK -> startCancelling(order, "Stock reservation timed out", true, true, now);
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

    // ---- helpers ---------------------------------------------------------------------------------------------

    private void waitFor(Order order, OrderStatus status, Duration timeout, OffsetDateTime now) {
        order.setStatus(status);
        order.setDeadlineAt(now.plus(timeout));
        order.setAttempts(0);
        metrics.transitioned(status);
    }

    private void startCancelling(Order order, String reason, boolean voidPayment, boolean releaseStock, OffsetDateTime now) {
        order.setFailureReason(limit(reason));
        order.setVoidPaymentPending(voidPayment);
        order.setReleaseStockPending(releaseStock);
        waitFor(order, OrderStatus.CANCELLING, properties.timeouts().compensation(), now);
        sendPendingCompensations(order);
    }

    private void sendPendingCompensations(Order order) {
        if (order.voidPaymentPending()) {
            commands.voidPayment(order);
        }
        if (order.releaseStockPending()) {
            commands.releaseStock(order);
        }
    }

    private static boolean isForTheOrdersAmount(Order order, SagaEvent event) {
        return order.amount().compareTo(event.amount()) == 0 && order.currency().equals(event.currency());
    }

    private static String money(BigDecimal amount, String currency) {
        return amount.toPlainString() + " " + currency;
    }

    /** All compensations confirmed: the order is cancelled. */
    private void resolveIfDone(Order order) {
        if (!order.voidPaymentPending() && !order.releaseStockPending()) {
            finish(order, OrderStatus.CANCELLED);
        }
    }

    private void finish(Order order, OrderStatus status) {
        order.setStatus(status);
        order.setDeadlineAt(null);
        order.setAttempts(0);
        metrics.transitioned(status);
    }

    private void needsAttention(Order order, String reason) {
        String earlier = order.failureReason();
        order.setFailureReason(limit(earlier == null ? reason : earlier + "; " + reason));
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
            pending.append("payment void");
        }
        if (order.releaseStockPending()) {
            pending.append(pending.isEmpty() ? "" : ", ").append("stock release");
        }
        return pending.toString();
    }

    private static String limit(String reason) {
        return reason.length() <= MAX_REASON_LENGTH ? reason : reason.substring(0, MAX_REASON_LENGTH - 1) + "…";
    }
}
