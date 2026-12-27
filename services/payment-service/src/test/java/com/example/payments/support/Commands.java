package com.example.payments.support;

import com.example.payments.commands.CommandType;
import com.example.payments.commands.PaymentCommand;

import java.math.BigDecimal;
import java.util.UUID;

/** Builds commands in the shape the order service sends them. */
public final class Commands {

    private Commands() {
    }

    public static PaymentCommand authorize(UUID orderId, String amount, String currency) {
        return new PaymentCommand(UUID.randomUUID(), CommandType.AUTHORIZE_PAYMENT, orderId, new BigDecimal(amount), currency);
    }

    public static PaymentCommand settle(UUID orderId) {
        return new PaymentCommand(UUID.randomUUID(), CommandType.SETTLE_PAYMENT, orderId, null, null);
    }

    public static PaymentCommand voidPayment(UUID orderId) {
        return new PaymentCommand(UUID.randomUUID(), CommandType.VOID_PAYMENT, orderId, null, null);
    }

    public static PaymentCommand refund(UUID orderId) {
        return new PaymentCommand(UUID.randomUUID(), CommandType.REFUND_PAYMENT, orderId, null, null);
    }

    /** The JSON body the order service puts on the topic for this command. */
    public static String json(PaymentCommand command) {
        String amount = command.amount() == null ? "" : ",\"amount\":\"" + command.amount().toPlainString() + "\"";
        String currency = command.currency() == null ? "" : ",\"currency\":\"" + command.currency() + "\"";
        return "{\"commandId\":\"" + command.commandId() + "\",\"commandType\":\"" + command.type().wireName()
                + "\",\"orderId\":\"" + command.orderId() + "\"" + amount + currency + "}";
    }
}
