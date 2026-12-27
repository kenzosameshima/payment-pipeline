package com.example.ledger.ledger;

import java.math.BigDecimal;

/** A currency's balance (total, entries) next to what its entries add up to. The two are equal unless something is wrong. */
public record BalanceCheck(String currency, BigDecimal total, long entries, BigDecimal entriesTotal, long entriesCount) {
}
