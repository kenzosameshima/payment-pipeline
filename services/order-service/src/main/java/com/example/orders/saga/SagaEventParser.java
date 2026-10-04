package com.example.orders.saga;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * Turns a message from the payment or inventory events topic into a {@link SagaEvent}, or says it is not for
 * the saga.
 *
 * Both topics carry events the saga has no use for (a payment being created, a payment made over the HTTP API
 * for no order at all), so "not mine" is an ordinary answer, not an error: an unknown event type, or a payment
 * event whose merchant reference is not an order id, is skipped. Only a message that cannot be read at all, or
 * has no event id to deduplicate on, is malformed. Unknown fields are ignored, so producers can add fields.
 */
@Component
public class SagaEventParser {

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Raw(UUID eventId, String eventType, UUID orderId, String merchantReference, UUID paymentId, String reason) {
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

        Optional<UUID> orderId = orderIdOf(raw);
        if (orderId.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new SagaEvent(raw.eventId(), type.get(), orderId.get(), raw.paymentId(), raw.reason()));
    }

    private static Optional<UUID> orderIdOf(Raw raw) {
        if (raw.orderId() != null) {
            return Optional.of(raw.orderId());
        }
        if (raw.merchantReference() == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(raw.merchantReference()));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}
