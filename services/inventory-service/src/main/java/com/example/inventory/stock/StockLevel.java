package com.example.inventory.stock;

/**
 * Stock of one SKU.
 *
 * @param available free to be reserved
 * @param reserved  held for orders that have not been released
 */
public record StockLevel(String sku, int available, int reserved) {
}
