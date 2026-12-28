package com.example.orders.order;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** What a unit of a SKU costs in a currency, and since when. */
public record Price(String sku, String currency, BigDecimal unitPrice, OffsetDateTime setAt) {
}
