package com.example.orders.saga;

import com.example.orders.support.Events;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SagaEventParserTest {

    private final SagaEventParser parser = new SagaEventParser(new ObjectMapper());

    private final UUID eventId = UUID.randomUUID();
    private final UUID orderId = UUID.randomUUID();
    private final UUID paymentId = UUID.randomUUID();

    @Test
    void readsAPaymentEventByItsOrderId() {
        Optional<SagaEvent> event = parser.parse(Events.paymentEventJson(eventId, "PaymentAuthorized", orderId, paymentId, null));

        assertThat(event).isPresent();
        assertThat(event.get().eventId()).isEqualTo(eventId);
        assertThat(event.get().type()).isEqualTo(SagaEventType.PAYMENT_AUTHORIZED);
        assertThat(event.get().orderId()).isEqualTo(orderId);
        assertThat(event.get().paymentId()).isEqualTo(paymentId);
        assertThat(event.get().amount()).isEqualByComparingTo("125.5");
        assertThat(event.get().currency()).isEqualTo("USD");
        assertThat(event.get().reason()).isNull();
    }

    /** The payment service may add a status, and the saga only looks for the ones it knows. */
    @Test
    void readsTheStatusOfThePaymentWhateverItIs() {
        String json = Events.paymentEventJson(eventId, "PaymentVoidRejected", orderId, paymentId, "no");

        assertThat(parser.parse(json).orElseThrow().paymentStatus()).isEqualTo("AUTHORIZED");
        assertThat(parser.parse(json.replace("\"AUTHORIZED\"", "\"SOMETHING_NEW\"")).orElseThrow().paymentStatus()).isEqualTo("SOMETHING_NEW");
        for (String unreadable : List.of("null", "7", "{\"name\":\"SETTLED\"}")) {
            assertThat(parser.parse(json.replace("\"AUTHORIZED\"", unreadable)).orElseThrow().paymentStatus()).as(unreadable).isNull();
        }
        assertThat(parser.parse(json.replace(",\"status\":\"AUTHORIZED\"", "")).orElseThrow().paymentStatus()).as("missing").isNull();
    }

    @Test
    void readsAnInventoryEventByItsOrderId() {
        Optional<SagaEvent> event = parser.parse(Events.inventoryEventJson(eventId, "StockReservationFailed", orderId, "Insufficient stock: A (not stocked)"));

        assertThat(event).isPresent();
        assertThat(event.get().type()).isEqualTo(SagaEventType.STOCK_RESERVATION_FAILED);
        assertThat(event.get().orderId()).isEqualTo(orderId);
        assertThat(event.get().reason()).isEqualTo("Insufficient stock: A (not stocked)");
    }

    @Test
    void readsTheReasonOfADecline() {
        Optional<SagaEvent> event = parser.parse(Events.paymentEventJson(eventId, "PaymentDeclined", orderId, paymentId, "over the limit"));

        assertThat(event.orElseThrow().reason()).isEqualTo("over the limit");
    }

    @Test
    void recognisesEveryEventTheSagaActsOn() {
        for (SagaEventType type : SagaEventType.values()) {
            String json = type.name().startsWith("PAYMENT")
                    ? Events.paymentEventJson(UUID.randomUUID(), type.wireName(), orderId, paymentId, null)
                    : Events.inventoryEventJson(UUID.randomUUID(), type.wireName(), orderId, null);

            assertThat(parser.parse(json)).as(type.wireName()).isPresent();
        }
    }

    @Test
    void skipsEventsThatAreNotTheSagasBusiness() {
        assertThat(parser.parse(Events.paymentEventJson(eventId, "PaymentCreated", orderId, paymentId, null))).isEmpty();
        assertThat(parser.parse(Events.inventoryEventJson(eventId, "SomethingNew", orderId, null))).isEmpty();
    }

    @Test
    void skipsAPaymentThatWasNotMadeForAnOrder() {
        assertThat(parser.parse(Events.httpPaymentEventJson(eventId, "PaymentSettled", "ORDER-1001", paymentId))).isEmpty();
        assertThat(parser.parse(Events.httpPaymentEventJson(eventId, "PaymentSettled", orderId.toString(), paymentId)))
                .as("whatever its merchant reference looks like").isEmpty();
    }

    @Test
    void readsAVoidForAnOrderThatNeverHadAPayment() {
        String json = "{\"eventId\":\"" + eventId + "\",\"eventType\":\"PaymentVoided\",\"orderId\":\"" + orderId + "\"}";

        assertThat(parser.parse(json)).isPresent();
    }

    @Test
    void rejectsAnEventThatMovesMoneyWithoutSayingWhichAndHowMuch() {
        for (String type : List.of("PaymentAuthorized", "PaymentSettled", "PaymentRefunded")) {
            String json = "{\"eventId\":\"" + eventId + "\",\"eventType\":\"" + type + "\",\"orderId\":\"" + orderId + "\"}";

            assertThatThrownBy(() -> parser.parse(json)).isInstanceOf(MalformedEventException.class).hasMessageContaining("amount");
        }
    }

    @Test
    void ignoresFieldsAddedByALaterVersionOfTheProducer() {
        String json = Events.inventoryEventJson(eventId, "StockReserved", orderId, null).replace("}", ",\"warehouse\":\"north\"}");

        assertThat(parser.parse(json)).isPresent();
    }

    @Test
    void rejectsAMessageThatIsNotJsonOrIsEmpty() {
        assertThatThrownBy(() -> parser.parse("this is not json")).isInstanceOf(MalformedEventException.class)
                .hasMessageContaining("not a valid event");
        assertThatThrownBy(() -> parser.parse(" ")).isInstanceOf(MalformedEventException.class);
        assertThatThrownBy(() -> parser.parse(null)).isInstanceOf(MalformedEventException.class);
    }

    @Test
    void rejectsAnEventTheSagaActsOnThatHasNoIdToDeduplicateOn() {
        String json = "{\"eventType\":\"StockReserved\",\"orderId\":\"" + orderId + "\"}";

        assertThatThrownBy(() -> parser.parse(json)).isInstanceOf(MalformedEventException.class).hasMessageContaining("no eventId");
    }
}
