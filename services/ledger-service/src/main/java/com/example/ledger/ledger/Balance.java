package com.example.ledger.ledger;

import java.math.BigDecimal;

/** What the provider owes us in one currency (the account PROVIDER_RECEIVABLE), and how many journal entries there are. */
public record Balance(String currency, BigDecimal total, long entries) {
}
