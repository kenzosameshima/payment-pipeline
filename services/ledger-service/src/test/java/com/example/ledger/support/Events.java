package com.example.ledger.support;

import com.example.ledger.event.PaymentEvent;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Random;
import java.util.UUID;

/** Builds payment events in the shape the payment service publishes. */
public final class Events {

    private static final Random RANDOM = new Random();

    private Events() {
    }

    public static String json(UUID eventId, String eventType, UUID paymentId, String amount, String currency) {
        return """
                {"eventId":"%s","eventType":"%s","occurredAt":"2026-10-04T14:09:57.430897Z","paymentId":"%s",\
                "merchantReference":"ORDER-%s","amount":"%s","currency":"%s","status":"SETTLED"}"""
                .formatted(eventId, eventType, paymentId, paymentId.toString().substring(0, 8), amount, currency);
    }

    public static String settledJson(UUID eventId, UUID paymentId, String amount, String currency) {
        return json(eventId, PaymentEvent.PAYMENT_SETTLED, paymentId, amount, currency);
    }

    public static PaymentEvent event(UUID eventId, String eventType, UUID paymentId, String amount, String currency) {
        return new PaymentEvent(eventId, eventType, OffsetDateTime.parse("2026-10-04T14:09:57.430897Z").withOffsetSameInstant(ZoneOffset.UTC),
                paymentId, "ORDER-" + paymentId.toString().substring(0, 8), new BigDecimal(amount), currency, "SETTLED");
    }

    public static PaymentEvent settled(UUID eventId, UUID paymentId, String amount, String currency) {
        return event(eventId, PaymentEvent.PAYMENT_SETTLED, paymentId, amount, currency);
    }

    public static PaymentEvent refunded(UUID eventId, UUID paymentId, String amount, String currency) {
        return event(eventId, PaymentEvent.PAYMENT_REFUNDED, paymentId, amount, currency);
    }

    /** A random currency code, so tests sharing a database never touch the same balance row. */
    public static String randomCurrency() {
        char[] code = new char[3];
        for (int i = 0; i < code.length; i++) {
            code[i] = (char) ('A' + RANDOM.nextInt(26));
        }
        return new String(code);
    }
}
