package com.example.orders.saga;

import java.util.Arrays;
import java.util.Optional;

/**
 * The events from the payment and inventory services that move a saga. Any other event on those topics (a
 * payment being created, say) is not the saga's business and is skipped. The wire names are the producers'
 * contract.
 */
public enum SagaEventType {

    PAYMENT_AUTHORIZED("PaymentAuthorized"),
    PAYMENT_DECLINED("PaymentDeclined"),
    PAYMENT_SETTLED("PaymentSettled"),
    PAYMENT_SETTLEMENT_REJECTED("PaymentSettlementRejected"),
    PAYMENT_VOIDED("PaymentVoided"),
    PAYMENT_VOID_REJECTED("PaymentVoidRejected"),
    PAYMENT_REFUNDED("PaymentRefunded"),
    PAYMENT_REFUND_REJECTED("PaymentRefundRejected"),
    STOCK_RESERVED("StockReserved"),
    STOCK_RESERVATION_FAILED("StockReservationFailed"),
    STOCK_RELEASED("StockReleased");

    private final String wireName;

    SagaEventType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static Optional<SagaEventType> fromWireName(String wireName) {
        return Arrays.stream(values()).filter(type -> type.wireName.equals(wireName)).findFirst();
    }
}
