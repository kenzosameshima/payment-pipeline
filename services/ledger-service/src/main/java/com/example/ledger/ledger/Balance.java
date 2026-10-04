package com.example.ledger.ledger;

import java.math.BigDecimal;

/** Settled total for one currency and how many payments it is made of. */
public record Balance(String currency, BigDecimal total, long entries) {
}
