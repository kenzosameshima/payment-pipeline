package com.example.orders.order;

import java.math.BigDecimal;

/**
 * A quantity of one SKU and what a unit of it cost when it was ordered.
 *
 * @param unitPrice null for an order from before the service set the prices
 */
public record PricedItem(String sku, int quantity, BigDecimal unitPrice) {
}
