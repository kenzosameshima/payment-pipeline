package com.example.inventory.stock;

/** A quantity of one SKU, in a command or an event. */
public record Item(String sku, int quantity) {
}
