package com.example.orders.order;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * An order and the state of its saga. The saga (OrderSaga) is the only thing that changes it, always while
 * holding the row's lock.
 */
public final class Order {

    private final UUID id;
    private final String owner;
    private final String idempotencyKey;
    private final String fingerprint;
    private final BigDecimal amount;
    private final String currency;
    private final OffsetDateTime createdAt;

    private OrderStatus status;
    private String failureReason;
    private UUID paymentId;
    private OffsetDateTime deadlineAt;
    private int attempts;
    private boolean voidPaymentPending;
    private boolean releaseStockPending;
    private boolean refundPaymentPending;
    private boolean paymentTaken;
    private boolean paymentUndoFailed;
    private OffsetDateTime updatedAt;

    public Order(UUID id, String owner, String idempotencyKey, String fingerprint, BigDecimal amount, String currency,
                 OrderStatus status, String failureReason, UUID paymentId, OffsetDateTime deadlineAt, int attempts,
                 boolean voidPaymentPending, boolean releaseStockPending, boolean refundPaymentPending, boolean paymentTaken,
                 boolean paymentUndoFailed, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
        this.id = id;
        this.owner = owner;
        this.idempotencyKey = idempotencyKey;
        this.fingerprint = fingerprint;
        this.amount = amount;
        this.currency = currency;
        this.status = status;
        this.failureReason = failureReason;
        this.paymentId = paymentId;
        this.deadlineAt = deadlineAt;
        this.attempts = attempts;
        this.voidPaymentPending = voidPaymentPending;
        this.releaseStockPending = releaseStockPending;
        this.refundPaymentPending = refundPaymentPending;
        this.paymentTaken = paymentTaken;
        this.paymentUndoFailed = paymentUndoFailed;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    /** A new order, waiting for its payment to be authorized. */
    public static Order placed(UUID id, String owner, String idempotencyKey, String fingerprint, BigDecimal amount,
                               String currency, OffsetDateTime now, OffsetDateTime deadline) {
        return new Order(id, Objects.requireNonNull(owner), idempotencyKey, fingerprint, amount, currency, OrderStatus.AWAITING_PAYMENT, null, null,
                deadline, 0, false, false, false, false, false, now, now);
    }

    public UUID id() {
        return id;
    }

    /** The subject of the token the order was placed with; null for an order placed before orders had owners. */
    public String owner() {
        return owner;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public String fingerprint() {
        return fingerprint;
    }

    public BigDecimal amount() {
        return amount;
    }

    public String currency() {
        return currency;
    }

    public OffsetDateTime createdAt() {
        return createdAt;
    }

    public OrderStatus status() {
        return status;
    }

    public String failureReason() {
        return failureReason;
    }

    public UUID paymentId() {
        return paymentId;
    }

    public OffsetDateTime deadlineAt() {
        return deadlineAt;
    }

    public int attempts() {
        return attempts;
    }

    public boolean voidPaymentPending() {
        return voidPaymentPending;
    }

    public boolean releaseStockPending() {
        return releaseStockPending;
    }

    public boolean refundPaymentPending() {
        return refundPaymentPending;
    }

    /** Whether the payment service has said that the money was taken. False means "not known", not "not taken"; it stays true after a refund. */
    public boolean paymentTaken() {
        return paymentTaken;
    }

    /** Whether the pending void or refund was answered without undoing the payment. False if there was no answer. */
    public boolean paymentUndoFailed() {
        return paymentUndoFailed;
    }

    public OffsetDateTime updatedAt() {
        return updatedAt;
    }

    public void setStatus(OrderStatus status) {
        this.status = status;
    }

    public void setFailureReason(String failureReason) {
        this.failureReason = failureReason;
    }

    public void setPaymentId(UUID paymentId) {
        this.paymentId = paymentId;
    }

    public void setDeadlineAt(OffsetDateTime deadlineAt) {
        this.deadlineAt = deadlineAt;
    }

    public void setAttempts(int attempts) {
        this.attempts = attempts;
    }

    public void setVoidPaymentPending(boolean voidPaymentPending) {
        this.voidPaymentPending = voidPaymentPending;
    }

    public void setReleaseStockPending(boolean releaseStockPending) {
        this.releaseStockPending = releaseStockPending;
    }

    public void setRefundPaymentPending(boolean refundPaymentPending) {
        this.refundPaymentPending = refundPaymentPending;
    }

    public void setPaymentTaken(boolean paymentTaken) {
        this.paymentTaken = paymentTaken;
    }

    public void setPaymentUndoFailed(boolean paymentUndoFailed) {
        this.paymentUndoFailed = paymentUndoFailed;
    }

    public void setUpdatedAt(OffsetDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
