package com.example.payments.events;

/**
 * Event names on the wire (the {@code event-type} header and the {@code eventType} payload field).
 * They are a contract with consumers: rename the enum constants freely, never the wire names.
 */
public enum PaymentEventType {

    PAYMENT_CREATED("PaymentCreated"),
    PAYMENT_AUTHORIZED("PaymentAuthorized"),
    PAYMENT_SETTLED("PaymentSettled");

    private final String wireName;

    PaymentEventType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
