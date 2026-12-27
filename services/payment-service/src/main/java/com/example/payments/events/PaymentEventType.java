package com.example.payments.events;

/**
 * Event names on the wire (the {@code event-type} header and the {@code eventType} payload field).
 * They are a contract with consumers: rename the enum constants freely, never the wire names.
 */
public enum PaymentEventType {

    PAYMENT_CREATED("PaymentCreated"),
    PAYMENT_AUTHORIZED("PaymentAuthorized"),
    PAYMENT_SETTLED("PaymentSettled"),
    /** The authorization was refused; the payload carries the reason. */
    PAYMENT_DECLINED("PaymentDeclined"),
    /** The payment was cancelled before settlement. */
    PAYMENT_VOIDED("PaymentVoided"),
    /** A settlement command could not be applied (the payment is not AUTHORIZED); the state is unchanged. */
    PAYMENT_SETTLEMENT_REJECTED("PaymentSettlementRejected"),
    /** A void command could not be applied (the payment is already SETTLED); the state is unchanged. */
    PAYMENT_VOID_REJECTED("PaymentVoidRejected"),
    /** The settled amount was given back, all of it. */
    PAYMENT_REFUNDED("PaymentRefunded"),
    /** A refund could not be made (the payment is not SETTLED, or the provider refused); the state is unchanged. */
    PAYMENT_REFUND_REJECTED("PaymentRefundRejected");

    private final String wireName;

    PaymentEventType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
