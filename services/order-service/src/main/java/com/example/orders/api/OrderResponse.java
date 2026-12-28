package com.example.orders.api;

import com.example.orders.order.Order;
import com.example.orders.order.OrderStatus;
import com.example.orders.order.PricedItem;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * An order as the API shows it. The amount is at the stored scale and the timestamps are UTC to the microsecond
 * (what the database returns), and the order is created in exactly that form, so the response to the original
 * request and every replay of it are identical.
 *
 * @param status        where the order is in its saga; poll it to follow the order
 * @param failureReason why the order was rejected or cancelled, or what needs attention; an order an
 *                      operator retried keeps it until it is confirmed; null otherwise
 */
public record OrderResponse(
        UUID id,
        OrderStatus status,
        BigDecimal amount,
        String currency,
        List<PricedItem> items,
        UUID paymentId,
        String failureReason,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    public static OrderResponse of(Order order, List<PricedItem> items) {
        return new OrderResponse(order.id(), order.status(), order.amount(), order.currency(), items,
                order.paymentId(), order.failureReason(), order.createdAt(), order.updatedAt());
    }
}
