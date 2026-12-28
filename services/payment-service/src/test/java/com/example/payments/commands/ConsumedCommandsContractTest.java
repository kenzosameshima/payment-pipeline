package com.example.payments.commands;

import com.example.payments.support.Contracts;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The parser reads every command in contracts/, which the order service is tested to send. */
class ConsumedCommandsContractTest {

    private static final String TOPIC = "payment.commands";
    private static final UUID ORDER = UUID.fromString("11111111-1111-4111-8111-111111111111");

    private static final Map<String, PaymentCommand> EXPECTED = Map.of(
            "authorize-payment", new PaymentCommand(id(1), CommandType.AUTHORIZE_PAYMENT, ORDER, new BigDecimal("125.5000"), "USD"),
            "settle-payment", new PaymentCommand(id(2), CommandType.SETTLE_PAYMENT, ORDER, null, null),
            "void-payment", new PaymentCommand(id(3), CommandType.VOID_PAYMENT, ORDER, null, null),
            "refund-payment", new PaymentCommand(id(6), CommandType.REFUND_PAYMENT, ORDER, null, null));

    private final PaymentCommandParser parser = new PaymentCommandParser(new ObjectMapper());

    @Test
    void readsEveryExample() {
        assertThat(Contracts.names(TOPIC)).containsExactlyInAnyOrderElementsOf(EXPECTED.keySet());
        EXPECTED.forEach((name, expected) ->
                assertThat(parser.parse(Contracts.body(TOPIC, name))).as(name).isEqualTo(expected));
    }

    @Test
    void acceptsAFieldItDoesNotKnow() {
        EXPECTED.forEach((name, expected) -> {
            String body = Contracts.json(Contracts.body(TOPIC, name)).put("addedLater", "x").toString();

            assertThat(parser.parse(body)).as(name).isEqualTo(expected);
        });
    }

    private static UUID id(int n) {
        return UUID.fromString("c0000000-0000-4000-8000-%012d".formatted(n));
    }
}
