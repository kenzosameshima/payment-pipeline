package com.example.inventory.stock;

import java.time.OffsetDateTime;

/**
 * Somebody set the free quantity of a SKU.
 *
 * @param availableBefore what was free at that moment, after what orders had taken; null if the change created the SKU
 * @param changedBy       the subject of the token it was set with
 */
public record StockChange(Integer availableBefore, int availableAfter, String changedBy, OffsetDateTime changedAt) {
}
