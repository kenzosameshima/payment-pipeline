package com.example.ledger.event;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A payment event as published by the payment service (schema version 1).
 *
 * Unknown fields are ignored on purpose: the producer may add fields without breaking consumers
 * that do not need them. Removing or renaming a field would be a breaking change.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PaymentEvent(
        UUID eventId,
        String eventType,
        OffsetDateTime occurredAt,
        UUID paymentId,
        String merchantReference,
        BigDecimal amount,
        String currency,
        String status) {

    public static final String PAYMENT_SETTLED = "PaymentSettled";
    public static final String PAYMENT_REFUNDED = "PaymentRefunded";

    public boolean isSettlement() {
        return PAYMENT_SETTLED.equals(eventType);
    }

    public boolean isRefund() {
        return PAYMENT_REFUNDED.equals(eventType);
    }
}
