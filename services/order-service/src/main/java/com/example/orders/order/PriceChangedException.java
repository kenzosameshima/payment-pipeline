package com.example.orders.order;

import java.math.BigDecimal;

/** The customer agreed to another total than the order costs. */
public class PriceChangedException extends RuntimeException {

    private final BigDecimal amount;

    public PriceChangedException(BigDecimal agreed, BigDecimal amount, String currency) {
        super("The order costs " + amount.toPlainString() + " " + currency + ", not " + agreed.toPlainString() + "; nothing was ordered");
        this.amount = amount;
    }

    /** What the order costs now. */
    public BigDecimal amount() {
        return amount;
    }
}
