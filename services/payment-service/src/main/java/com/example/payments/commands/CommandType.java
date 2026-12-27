package com.example.payments.commands;

import java.util.Arrays;
import java.util.Optional;

/**
 * Commands the payment service accepts on {@code payment.commands}. The wire names are a contract with the
 * sender: rename the constants freely, never the names.
 */
public enum CommandType {

    AUTHORIZE_PAYMENT("AuthorizePayment"),
    SETTLE_PAYMENT("SettlePayment"),
    VOID_PAYMENT("VoidPayment"),
    REFUND_PAYMENT("RefundPayment");

    private final String wireName;

    CommandType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static Optional<CommandType> fromWireName(String wireName) {
        return Arrays.stream(values()).filter(type -> type.wireName.equals(wireName)).findFirst();
    }
}
