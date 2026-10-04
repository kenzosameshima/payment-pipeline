package com.example.payments.events;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * The JSON body of every payment event (schema version 1). The amount is a string so no consumer
 * ever reads money through a floating point type. The reason is present only on events that need one
 * (a decline or a rejection), and absent otherwise, so events without one are unchanged.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PaymentEventPayload(
        UUID eventId,
        String eventType,
        OffsetDateTime occurredAt,
        UUID paymentId,
        String merchantReference,
        String amount,
        String currency,
        String status,
        String reason) {
}
