package com.example.ledger.event;

import com.example.ledger.support.Events;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentEventParserTest {

    private final ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
    private final PaymentEventParser parser = new PaymentEventParser(mapper);

    private final UUID eventId = UUID.randomUUID();
    private final UUID paymentId = UUID.randomUUID();

    @Test
    void parsesASettlementWithTheAmountAsAString() {
        PaymentEvent event = parser.parse(Events.settledJson(eventId, paymentId, "125.5000", "USD"));

        assertThat(event.eventId()).isEqualTo(eventId);
        assertThat(event.paymentId()).isEqualTo(paymentId);
        assertThat(event.isSettlement()).isTrue();
        assertThat(event.amount()).isEqualByComparingTo(new BigDecimal("125.5"));
        assertThat(event.currency()).isEqualTo("USD");
    }

    @Test
    void ignoresFieldsAddedByALaterVersionOfTheProducer() {
        String body = Events.settledJson(eventId, paymentId, "10", "EUR")
                .replace("\"status\"", "\"riskScore\":0.12,\"status\"");

        assertThat(parser.parse(body).eventId()).isEqualTo(eventId);
    }

    @Test
    void doesNotRequireAmountOrCurrencyForEventsItDoesNotActOn() {
        String created = """
                {"eventId":"%s","eventType":"PaymentCreated","occurredAt":"2026-10-04T14:09:57Z","paymentId":"%s"}"""
                .formatted(eventId, paymentId);

        PaymentEvent event = parser.parse(created);

        assertThat(event.isSettlement()).isFalse();
    }

    @Test
    void acceptsAVoidForAnOrderThatNeverHadAPayment() {
        String voided = """
                {"eventId":"%s","eventType":"PaymentVoided","occurredAt":"2026-10-04T14:09:57Z","orderId":"%s","status":"VOIDED"}"""
                .formatted(eventId, UUID.randomUUID());

        assertThat(parser.parse(voided).isSettlement()).isFalse();
    }

    @Test
    void rejectsASettlementThatDoesNotSayWhichPayment() {
        String body = Events.settledJson(eventId, paymentId, "10", "USD").replace("\"paymentId\":\"" + paymentId + "\",", "");

        assertThatThrownBy(() -> parser.parse(body)).isInstanceOf(MalformedEventException.class).hasMessageContaining("paymentId");
    }

    @Test
    void rejectsAMessageThatIsNotJson() {
        assertThatThrownBy(() -> parser.parse("this is not json"))
                .isInstanceOf(MalformedEventException.class)
                .hasMessageContaining("not a valid payment event");
    }

    @Test
    void rejectsAnEmptyBody() {
        assertThatThrownBy(() -> parser.parse("  ")).isInstanceOf(MalformedEventException.class);
        assertThatThrownBy(() -> parser.parse(null)).isInstanceOf(MalformedEventException.class);
    }

    @Test
    void rejectsAnEventWithoutAnId() {
        String body = Events.settledJson(eventId, paymentId, "10", "USD").replace(eventId.toString(), "");

        assertThatThrownBy(() -> parser.parse(body)).isInstanceOf(MalformedEventException.class);
    }

    @Test
    void rejectsASettlementWithoutAnAmount() {
        String body = """
                {"eventId":"%s","eventType":"PaymentSettled","occurredAt":"2026-10-04T14:09:57Z","paymentId":"%s",\
                "merchantReference":"ORDER-1","currency":"USD"}""".formatted(eventId, paymentId);

        assertThatThrownBy(() -> parser.parse(body))
                .isInstanceOf(MalformedEventException.class)
                .hasMessageContaining("amount");
    }

    @Test
    void rejectsARefundWithoutAnAmount() {
        String body = Events.json(eventId, PaymentEvent.PAYMENT_REFUNDED, paymentId, "10", "USD").replace("\"amount\":\"10\",", "");
        assertThatThrownBy(() -> parser.parse(body)).isInstanceOf(MalformedEventException.class).hasMessageContaining("amount");
    }

    @Test
    void rejectsAnAmountThatIsNotANumber() {
        assertThatThrownBy(() -> parser.parse(Events.settledJson(eventId, paymentId, "twelve", "USD")))
                .isInstanceOf(MalformedEventException.class);
    }

    @Test
    void rejectsAZeroOrNegativeAmount() {
        assertThatThrownBy(() -> parser.parse(Events.settledJson(eventId, paymentId, "0", "USD")))
                .isInstanceOf(MalformedEventException.class);
        assertThatThrownBy(() -> parser.parse(Events.settledJson(eventId, paymentId, "-5", "USD")))
                .isInstanceOf(MalformedEventException.class);
    }

    @Test
    void rejectsACurrencyThatIsNotThreeLetters() {
        assertThatThrownBy(() -> parser.parse(Events.settledJson(eventId, paymentId, "10", "usd")))
                .isInstanceOf(MalformedEventException.class)
                .hasMessageContaining("currency");
    }
}
