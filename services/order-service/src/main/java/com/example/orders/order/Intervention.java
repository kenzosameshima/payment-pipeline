package com.example.orders.order;

import java.time.OffsetDateTime;

/**
 * What an operator did to an order.
 *
 * @param operator the subject of the token it was done with
 */
public record Intervention(Action action, String operator, String note, OrderStatus statusBefore, OrderStatus statusAfter,
                           OffsetDateTime createdAt) {

    public enum Action {
        /** What was left unanswered was asked again. */
        RETRY,
        /** The order was closed by hand. */
        RESOLVE,
        /** The money was asked back for the customer, and the stock with it. */
        REFUND
    }
}
