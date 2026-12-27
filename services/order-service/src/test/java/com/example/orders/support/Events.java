package com.example.orders.support;

import com.example.orders.saga.SagaEvent;
import com.example.orders.saga.SagaEventType;

import java.math.BigDecimal;
import java.util.UUID;

/** Builds the events the payment and inventory services publish, in the shape they publish them. */
public final class Events {

    /** What the orders in the saga tests cost. */
    private static final BigDecimal AMOUNT = new BigDecimal("125.5000");
    private static final String CURRENCY = "USD";

    private Events() {
    }

    // ---- as the saga receives them -----------------------------------------------------------------------------

    public static SagaEvent paymentAuthorized(UUID orderId, UUID paymentId) {
        return paymentAuthorized(orderId, paymentId, AMOUNT, CURRENCY);
    }

    public static SagaEvent paymentAuthorized(UUID orderId, UUID paymentId, BigDecimal amount, String currency) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_AUTHORIZED, orderId, paymentId, amount, currency, "AUTHORIZED", null);
    }

    public static SagaEvent paymentDeclined(UUID orderId, String reason) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_DECLINED, orderId, UUID.randomUUID(), AMOUNT, CURRENCY, "DECLINED", reason);
    }

    public static SagaEvent stockReserved(UUID orderId) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.STOCK_RESERVED, orderId, null, null, null, null, null);
    }

    public static SagaEvent stockReservationFailed(UUID orderId, String reason) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.STOCK_RESERVATION_FAILED, orderId, null, null, null, null, reason);
    }

    public static SagaEvent paymentSettled(UUID orderId, UUID paymentId) {
        return paymentSettled(orderId, paymentId, AMOUNT, CURRENCY);
    }

    public static SagaEvent paymentSettled(UUID orderId, UUID paymentId, BigDecimal amount, String currency) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_SETTLED, orderId, paymentId, amount, currency, "SETTLED", null);
    }

    public static SagaEvent paymentSettlementRejected(UUID orderId, String reason) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_SETTLEMENT_REJECTED, orderId, UUID.randomUUID(), AMOUNT, CURRENCY, "VOIDED", reason);
    }

    public static SagaEvent paymentVoided(UUID orderId) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_VOIDED, orderId, UUID.randomUUID(), AMOUNT, CURRENCY, "VOIDED", null);
    }

    /** The void of a payment that was settled. */
    public static SagaEvent paymentVoidRejected(UUID orderId, String reason) {
        return paymentVoidRejected(orderId, "SETTLED", reason);
    }

    public static SagaEvent paymentVoidRejected(UUID orderId, String status, String reason) {
        return paymentVoidRejected(orderId, UUID.randomUUID(), status, reason);
    }

    public static SagaEvent paymentVoidRejected(UUID orderId, UUID paymentId, String status, String reason) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_VOID_REJECTED, orderId, paymentId, AMOUNT, CURRENCY, status, reason);
    }

    public static SagaEvent paymentRefunded(UUID orderId, UUID paymentId) {
        return paymentRefunded(orderId, paymentId, AMOUNT, CURRENCY);
    }

    public static SagaEvent paymentRefunded(UUID orderId, UUID paymentId, BigDecimal amount, String currency) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_REFUNDED, orderId, paymentId, amount, currency, "REFUNDED", null);
    }

    public static SagaEvent paymentRefundRejected(UUID orderId, String status, String reason) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.PAYMENT_REFUND_REJECTED, orderId, UUID.randomUUID(), AMOUNT, CURRENCY, status, reason);
    }

    public static SagaEvent stockReleased(UUID orderId) {
        return new SagaEvent(UUID.randomUUID(), SagaEventType.STOCK_RELEASED, orderId, null, null, null, null, null);
    }

    // ---- as they appear on the topics ----------------------------------------------------------------------------

    /** An event of a payment made for an order: only those carry an orderId. */
    public static String paymentEventJson(UUID eventId, String eventType, UUID orderId, UUID paymentId, String reason) {
        String reasonField = reason == null ? "" : ",\"reason\":\"" + reason + "\"";
        return "{\"eventId\":\"" + eventId + "\",\"eventType\":\"" + eventType + "\",\"occurredAt\":\"2026-10-04T14:09:57.430897Z\","
                + "\"paymentId\":\"" + paymentId + "\",\"orderId\":\"" + orderId + "\",\"merchantReference\":\"" + orderId + "\",\"amount\":\"125.5000\","
                + "\"currency\":\"USD\",\"status\":\"AUTHORIZED\"" + reasonField + "}";
    }

    /** An event of a payment made over the payment service's HTTP API, whose caller chose the merchant reference. */
    public static String httpPaymentEventJson(UUID eventId, String eventType, String merchantReference, UUID paymentId) {
        return "{\"eventId\":\"" + eventId + "\",\"eventType\":\"" + eventType + "\",\"occurredAt\":\"2026-10-04T14:09:57.430897Z\","
                + "\"paymentId\":\"" + paymentId + "\",\"merchantReference\":\"" + merchantReference + "\",\"amount\":\"0.0100\","
                + "\"currency\":\"USD\",\"status\":\"AUTHORIZED\"}";
    }

    public static String inventoryEventJson(UUID eventId, String eventType, UUID orderId, String reason) {
        String reasonField = reason == null ? "" : ",\"reason\":\"" + reason + "\"";
        return "{\"eventId\":\"" + eventId + "\",\"eventType\":\"" + eventType + "\",\"occurredAt\":\"2026-10-04T14:09:57.430897Z\","
                + "\"orderId\":\"" + orderId + "\",\"items\":[{\"sku\":\"WIDGET-1\",\"quantity\":2}]" + reasonField + "}";
    }
}
