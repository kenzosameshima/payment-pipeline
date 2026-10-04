package com.example.orders.order;

/** A quantity of one SKU, in an order and in the commands sent for it. */
public record OrderItem(String sku, int quantity) {
}
