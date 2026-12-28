package com.example.orders.order;

import java.math.BigDecimal;
import java.util.Currency;

/** Whether an amount can exist in a currency: USD has 2 decimals, JPY none, KWD 3. */
public final class CurrencyDecimals {

    private CurrencyDecimals() {
    }

    /** False for too many decimals (trailing zeros do not count), and for a code that is not a currency with a minor unit. */
    public static boolean allow(BigDecimal amount, String currency) {
        int decimals;
        try {
            decimals = Currency.getInstance(currency).getDefaultFractionDigits();
        } catch (IllegalArgumentException ex) {
            return false;
        }
        // -1 marks codes that are not money to pay with, such as XXX (no currency) or XAU (gold).
        return decimals >= 0 && amount.stripTrailingZeros().scale() <= decimals;
    }

    /** An amount the currency allows, with as many decimals as it is written with: 12.50 USD, 1250 JPY. */
    public static BigDecimal shown(BigDecimal amount, String currency) {
        return amount.setScale(Currency.getInstance(currency).getDefaultFractionDigits());
    }
}
