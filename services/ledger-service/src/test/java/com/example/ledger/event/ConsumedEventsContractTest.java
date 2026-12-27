package com.example.ledger.event;

import com.example.ledger.support.Contracts;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The ledger's parser reads every payment event in contracts/, which the payment service is tested to publish. */
class ConsumedEventsContractTest {

    private static final String TOPIC = "payment.events";

    private static final OffsetDateTime WHEN = OffsetDateTime.parse("2026-10-04T14:09:57.430897Z");
    private static final String ORDER = "11111111-1111-4111-8111-111111111111";
    private static final UUID PAYMENT = UUID.fromString("22222222-2222-4222-8222-222222222222");

    private final ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
    private final PaymentEventParser parser = new PaymentEventParser(mapper);

    private static Map<String, PaymentEvent> expected() {
        Map<String, PaymentEvent> events = new LinkedHashMap<>();
        events.put("payment-created", event(1, "PaymentCreated", ORDER, "125.5000", "CREATED"));
        events.put("payment-authorized", event(2, "PaymentAuthorized", ORDER, "125.5000", "AUTHORIZED"));
        events.put("payment-settled", event(3, "PaymentSettled", ORDER, "125.5000", "SETTLED"));
        events.put("payment-declined", event(4, "PaymentDeclined", ORDER, "10000.0100", "DECLINED"));
        events.put("payment-voided", event(5, "PaymentVoided", ORDER, "125.5000", "VOIDED"));
        events.put("payment-voided-after-decline", event(6, "PaymentVoided", ORDER, "10000.0100", "DECLINED"));
        events.put("payment-voided-without-payment",
                new PaymentEvent(id(7), "PaymentVoided", WHEN, null, null, null, null, "VOIDED"));
        events.put("payment-settlement-rejected", event(8, "PaymentSettlementRejected", ORDER, "125.5000", "VOIDED"));
        events.put("payment-void-rejected", event(9, "PaymentVoidRejected", ORDER, "125.5000", "SETTLED"));
        events.put("payment-created-over-http", event(10, "PaymentCreated", "INVOICE-1001", "125.5000", "CREATED"));
        events.put("payment-authorized-over-http", event(11, "PaymentAuthorized", "INVOICE-1001", "125.5000", "AUTHORIZED"));
        events.put("payment-settled-over-http", event(12, "PaymentSettled", "INVOICE-1001", "125.5000", "SETTLED"));
        events.put("payment-refunded", event(17, "PaymentRefunded", ORDER, "125.5000", "REFUNDED"));
        events.put("payment-refund-rejected", event(18, "PaymentRefundRejected", ORDER, "125.5000", "VOIDED"));
        events.put("payment-refunded-over-http", event(19, "PaymentRefunded", "INVOICE-1001", "125.5000", "REFUNDED"));
        return events;
    }

    @Test
    void readsEveryExample() {
        assertThat(Contracts.names(TOPIC)).containsExactlyInAnyOrderElementsOf(expected().keySet());
        expected().forEach((name, expected) -> {
            PaymentEvent event = parser.parse(Contracts.body(TOPIC, name));

            assertThat(event).as(name).isEqualTo(expected);
            assertThat(event.isSettlement()).as(name).isEqualTo(name.startsWith("payment-settled"));
            assertThat(event.isRefund()).as(name).isEqualTo(name.startsWith("payment-refunded"));
        });
    }

    @Test
    void acceptsAFieldItDoesNotKnow() {
        expected().forEach((name, expected) -> {
            String body = Contracts.json(Contracts.body(TOPIC, name)).put("addedLater", "x").toString();

            assertThat(parser.parse(body)).as(name).isEqualTo(expected);
        });
    }

    private static PaymentEvent event(int n, String type, String merchantReference, String amount, String status) {
        return new PaymentEvent(id(n), type, WHEN, PAYMENT, merchantReference, new BigDecimal(amount), "USD", status);
    }

    private static UUID id(int n) {
        return UUID.fromString("e0000000-0000-4000-8000-%012d".formatted(n));
    }
}
