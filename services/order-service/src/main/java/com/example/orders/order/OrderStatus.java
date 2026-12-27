package com.example.orders.order;

/** Where an order is in its saga. See the state diagram in the service README. */
public enum OrderStatus {

    /** AuthorizePayment sent; waiting to hear whether the payment was authorized or declined. */
    AWAITING_PAYMENT,
    /** Payment authorized, ReserveStock sent; waiting to hear whether the stock is held. */
    AWAITING_STOCK,
    /** Stock held, SettlePayment sent; waiting for the settlement. The point of no return: it is retried, never undone. */
    AWAITING_SETTLEMENT,
    /** A step failed or timed out, or an operator refunds the order, and what was done is being undone; the pending flags say which are not confirmed. */
    CANCELLING,
    /** Paid and stocked. Finished. */
    CONFIRMED,
    /** Undone after a failure. Finished. */
    CANCELLED,
    /** The payment was declined; there was nothing to undo. Finished. */
    REJECTED,
    /** Automation has given up (a step was not confirmed after the retries, or money has moved and cannot be undone). A person must look. */
    NEEDS_ATTENTION
}
