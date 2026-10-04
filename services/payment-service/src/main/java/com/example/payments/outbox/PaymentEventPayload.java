package com.example.payments.outbox;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * The JSON body of every payment event (schema version 1). The amount is a string so no consumer
 * ever reads money through a floating point type.
 */
public record PaymentEventPayload(
        UUID eventId,
        String eventType,
        OffsetDateTime occurredAt,
        UUID paymentId,
        String merchantReference,
        String amount,
        String currency,
        String status) {
}
