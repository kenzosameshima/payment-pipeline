package com.example.orders.saga;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

/**
 * Turns a message from the payment or inventory events topic into a {@link SagaEvent}, or says it is not for
 * the saga.
 *
 * Both topics carry events the saga has no use for (a payment being created, a payment made over the HTTP API
 * for no order at all), so "not mine" is an ordinary answer, not an error: an unknown event type, or an event
 * without an order id, is skipped. The merchant reference of a payment is never taken for an order id: a caller of
 * the HTTP API can write anything there. A message that cannot be read at all, has no event id to deduplicate on, or
 * says an order was paid or refunded without saying which payment and how much, is malformed.
 * Unknown fields are ignored, so producers can add fields.
 */
@Component
public class SagaEventParser {

    /** The status is read as it comes: a new one, or none, must not make an event unreadable. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Raw(UUID eventId, String eventType, UUID orderId, UUID paymentId,
                       BigDecimal amount, String currency, JsonNode status, String reason) {
    }

    private final ObjectMapper objectMapper;

    public SagaEventParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public Optional<SagaEvent> parse(String body) {
        if (body == null || body.isBlank()) {
            throw new MalformedEventException("The message body is empty", null);
        }

        Raw raw;
        try {
            raw = objectMapper.readValue(body, Raw.class);
        } catch (JsonProcessingException ex) {
            throw new MalformedEventException("The message is not a valid event: " + ex.getOriginalMessage(), ex);
        }
        if (raw == null) {
            throw new MalformedEventException("The message is not a valid event: null", null);
        }

        Optional<SagaEventType> type = SagaEventType.fromWireName(raw.eventType());
        if (type.isEmpty()) {
            return Optional.empty();
        }
        if (raw.eventId() == null) {
            throw new MalformedEventException("A " + raw.eventType() + " event has no eventId", null);
        }

        if (raw.orderId() == null) {
            return Optional.empty();
        }
        boolean compared = switch (type.get()) {
            case PAYMENT_AUTHORIZED, PAYMENT_SETTLED, PAYMENT_REFUNDED -> true;
            default -> false;
        };
        if (compared && (raw.paymentId() == null || raw.amount() == null || raw.currency() == null)) {
            throw new MalformedEventException("A " + raw.eventType() + " event needs a paymentId, an amount and a currency (event "
                    + raw.eventId() + ")", null);
        }
        return Optional.of(new SagaEvent(raw.eventId(), type.get(), raw.orderId(), raw.paymentId(), raw.amount(), raw.currency(),
                raw.status() != null && raw.status().isTextual() ? raw.status().textValue() : null, raw.reason()));
    }
}
