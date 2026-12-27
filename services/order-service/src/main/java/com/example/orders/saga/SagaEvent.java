package com.example.orders.saga;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * An event that moves a saga, reduced to what the saga needs.
 *
 * @param eventId   identity of the event; applying it twice is harmless because the id is recorded
 * @param orderId   the order it concerns
 * @param paymentId the payment, for payment events
 * @param amount    what the payment is for, with its currency, for payment events
 * @param paymentStatus what the payment is now, in the payment service's words, for payment events; null if the event does not say
 * @param reason    why, for declines, rejections and failures
 */
public record SagaEvent(UUID eventId, SagaEventType type, UUID orderId, UUID paymentId, BigDecimal amount,
                        String currency, String paymentStatus, String reason) {
}
