package com.example.orders.saga;

import com.example.orders.support.Contracts;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The saga's parser reads every event in contracts/, which the participants are tested to publish. */
class ConsumedEventsContractTest {

    private static final String PAYMENT = "payment.events";
    private static final String INVENTORY = "inventory.events";

    private static final UUID ORDER = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID PAYMENT_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");

    private final SagaEventParser parser = new SagaEventParser(new ObjectMapper());

    /** What the saga gets from each payment event; empty for the ones it skips. */
    private static Map<String, Optional<SagaEvent>> paymentEvents() {
        Map<String, Optional<SagaEvent>> events = new LinkedHashMap<>();
        events.put("payment-created", Optional.empty());
        events.put("payment-authorized", payment(2, SagaEventType.PAYMENT_AUTHORIZED, "125.5000", "AUTHORIZED", null));
        events.put("payment-settled", payment(3, SagaEventType.PAYMENT_SETTLED, "125.5000", "SETTLED", null));
        events.put("payment-declined", payment(4, SagaEventType.PAYMENT_DECLINED, "10000.0100", "DECLINED",
                "The amount exceeds the authorization limit of 10000.00"));
        events.put("payment-voided", payment(5, SagaEventType.PAYMENT_VOIDED, "125.5000", "VOIDED", null));
        events.put("payment-voided-after-decline", payment(6, SagaEventType.PAYMENT_VOIDED, "10000.0100", "DECLINED",
                "Nothing to void: the payment was declined"));
        events.put("payment-voided-without-payment", Optional.of(new SagaEvent(id(7), SagaEventType.PAYMENT_VOIDED, ORDER,
                null, null, null, "VOIDED", "Nothing to void: there is no payment for the order")));
        events.put("payment-settlement-rejected", payment(8, SagaEventType.PAYMENT_SETTLEMENT_REJECTED, "125.5000", "VOIDED",
                "The payment is VOIDED; only AUTHORIZED payments can be settled"));
        events.put("payment-void-rejected", payment(9, SagaEventType.PAYMENT_VOID_REJECTED, "125.5000", "SETTLED",
                "The payment is already SETTLED and cannot be voided"));
        events.put("payment-refunded", payment(17, SagaEventType.PAYMENT_REFUNDED, "125.5000", "REFUNDED", null));
        events.put("payment-refund-rejected", payment(18, SagaEventType.PAYMENT_REFUND_REJECTED, "125.5000", "VOIDED",
                "The payment is VOIDED; only SETTLED payments can be refunded"));
        // Made over the HTTP API, for no order.
        events.put("payment-created-over-http", Optional.empty());
        events.put("payment-authorized-over-http", Optional.empty());
        events.put("payment-settled-over-http", Optional.empty());
        events.put("payment-refunded-over-http", Optional.empty());
        return events;
    }

    private static Map<String, Optional<SagaEvent>> inventoryEvents() {
        return Map.of(
                "stock-reserved", stock(13, SagaEventType.STOCK_RESERVED, null),
                "stock-reservation-failed", stock(14, SagaEventType.STOCK_RESERVATION_FAILED,
                        "Insufficient stock: WIDGET-1 (requested 2, available 1)"),
                "stock-released", stock(15, SagaEventType.STOCK_RELEASED, null),
                "stock-released-nothing-held", stock(16, SagaEventType.STOCK_RELEASED, null));
    }

    @Test
    void readsOrSkipsEveryExample() {
        check(PAYMENT, paymentEvents(), false);
        check(INVENTORY, inventoryEvents(), false);
    }

    @Test
    void acceptsAFieldItDoesNotKnow() {
        check(PAYMENT, paymentEvents(), true);
        check(INVENTORY, inventoryEvents(), true);
    }

    private void check(String topic, Map<String, Optional<SagaEvent>> expected, boolean withAnotherField) {
        assertThat(Contracts.names(topic)).containsExactlyInAnyOrderElementsOf(expected.keySet());
        expected.forEach((name, event) -> {
            String body = Contracts.body(topic, name);
            if (withAnotherField) {
                body = Contracts.json(body).put("addedLater", "x").toString();
            }
            assertThat(parser.parse(body)).as(name).isEqualTo(event);
        });
    }

    private static Optional<SagaEvent> payment(int n, SagaEventType type, String amount, String status, String reason) {
        return Optional.of(new SagaEvent(id(n), type, ORDER, PAYMENT_ID, new BigDecimal(amount), "USD", status, reason));
    }

    private static Optional<SagaEvent> stock(int n, SagaEventType type, String reason) {
        return Optional.of(new SagaEvent(id(n), type, ORDER, null, null, null, null, reason));
    }

    private static UUID id(int n) {
        return UUID.fromString("e0000000-0000-4000-8000-%012d".formatted(n));
    }
}
