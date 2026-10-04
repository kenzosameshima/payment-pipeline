package com.example.orders.support;

import com.example.orders.saga.SagaEvent;
import com.example.orders.saga.SagaEventType;

import java.util.UUID;

/** Builds the events the payment and inventory services publish, in the shape they publish them. */
public final class Events {

    private Events() {
    }

    // ---- as the saga receives them -----------------------------------------------------------------------------

    public static SagaEvent paymentAuthorized(UUID orderId, UUID paymentId) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_AUTHORIZED, orderId, paymentId, null);
    }

    public static SagaEvent paymentDeclined(UUID orderId, String reason) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_DECLINED, orderId, UUID.randomUUID(), reason);
    }

    public static SagaEvent stockReserved(UUID orderId) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.STOCK_RESERVED, orderId, null, null);
    }

    public static SagaEvent stockReservationFailed(UUID orderId, String reason) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.STOCK_RESERVATION_FAILED, orderId, null, reason);
    }

    public static SagaEvent paymentSettled(UUID orderId) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_SETTLED, orderId, UUID.randomUUID(), null);
    }

    public static SagaEvent paymentSettlementRejected(UUID orderId, String reason) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_SETTLEMENT_REJECTED, orderId, UUID.randomUUID(), reason);
    }

    public static SagaEvent paymentVoided(UUID orderId) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_VOIDED, orderId, UUID.randomUUID(), null);
    }

    public static SagaEvent paymentVoidRejected(UUID orderId, String reason) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_VOID_REJECTED, orderId, UUID.randomUUID(), reason);
    }

    public static SagaEvent stockReleased(UUID orderId) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.STOCK_RELEASED, orderId, null, null);
    }

    // ---- as they appear on the topics ----------------------------------------------------------------------------

    /** A payment event: the order id travels as the payment's merchant reference. */
    public static String paymentEventJson(UUID eventId, String eventType, UUID orderId, UUID paymentId, String reason) {
        String reasonField = reason == null ? "" : ",\"reason\":\"" + reason + "\"";
        return "{\"eventId\":\"" + eventId + "\",\"eventType\":\"" + eventType + "\",\"occurredAt\":\"2026-10-04T14:09:57.430897Z\","
                + "\"paymentId\":\"" + paymentId + "\",\"merchantReference\":\"" + orderId + "\",\"amount\":\"125.5000\","
                + "\"currency\":\"USD\",\"status\":\"AUTHORIZED\"" + reasonField + "}";
    }

    public static String inventoryEventJson(UUID eventId, String eventType, UUID orderId, String reason) {
        String reasonField = reason == null ? "" : ",\"reason\":\"" + reason + "\"";
        return "{\"eventId\":\"" + eventId + "\",\"eventType\":\"" + eventType + "\",\"occurredAt\":\"2026-10-04T14:09:57.430897Z\","
                + "\"orderId\":\"" + orderId + "\",\"items\":[{\"sku\":\"WIDGET-1\",\"quantity\":2}]" + reasonField + "}";
    }
}
