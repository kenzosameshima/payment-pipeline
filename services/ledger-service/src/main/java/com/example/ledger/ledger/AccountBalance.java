package com.example.ledger.ledger;

import java.math.BigDecimal;

/** What an account holds in one currency. Debits are positive, credits negative, so all accounts add up to zero. */
public record AccountBalance(String currency, String account, BigDecimal balance) {
}
