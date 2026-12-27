package com.example.orders.api;

import com.example.orders.order.Order;
import com.example.orders.order.OrderStatus;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * An order as the reconciliation reads it. This is its contract: do not change it for the sake of the other responses.
 *
 * @param paymentId null if the payment was never authorized
 * @param amount    text, so that no reader turns money into a floating-point number
 */
public record OrderExportRow(UUID id, OrderStatus status, UUID paymentId, String amount, String currency, OffsetDateTime updatedAt) {

    public static OrderExportRow of(Order order) {
        return new OrderExportRow(order.id(), order.status(), order.paymentId(), order.amount().toPlainString(), order.currency(), order.updatedAt());
    }
}
