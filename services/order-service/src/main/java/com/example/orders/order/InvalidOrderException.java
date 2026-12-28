package com.example.orders.order;

import java.math.BigDecimal;

/** The request is well formed but cannot be an order (for example the lines of one SKU add up to too much). */
public class InvalidOrderException extends RuntimeException {

    public InvalidOrderException(String message) {
        super(message);
    }

    public static InvalidOrderException impossibleAmount(BigDecimal amount, String currency) {
        return new InvalidOrderException("The amount " + amount.toPlainString() + " is not possible in " + currency
                + ": it has too many decimals, or the currency is not a known one");
    }
}
