package com.example.ledger.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * Turns the Kafka message body into a {@link PaymentEvent}, rejecting anything this service cannot
 * act on. Only the fields the ledger uses are required, and only for the events it acts on, so the
 * producer can evolve the other event types freely.
 */
@Component
public class PaymentEventParser {

    private final ObjectMapper objectMapper;

    public PaymentEventParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public PaymentEvent parse(String body) {
        if (body == null || body.isBlank()) {
            throw new MalformedEventException("The message body is empty", null);
        }

        PaymentEvent event;
        try {
            event = objectMapper.readValue(body, PaymentEvent.class);
        } catch (JsonProcessingException ex) {
            throw new MalformedEventException("The message is not a valid payment event: " + ex.getOriginalMessage(), ex);
        }

        require(event != null, "eventId", null);
        require(event.eventId() != null, "eventId", event);
        require(event.eventType() != null && !event.eventType().isBlank(), "eventType", event);
        require(event.occurredAt() != null, "occurredAt", event);
        if (event.isSettlement() || event.isRefund()) {
            require(event.paymentId() != null, "paymentId", event);
            require(event.merchantReference() != null && !event.merchantReference().isBlank(), "merchantReference", event);
            require(event.amount() != null && event.amount().compareTo(BigDecimal.ZERO) > 0, "amount (a positive number)", event);
            require(event.currency() != null && event.currency().matches("[A-Z]{3}"), "currency (3 letters)", event);
        }
        return event;
    }

    private static void require(boolean valid, String field, PaymentEvent event) {
        if (!valid) {
            String id = event == null || event.eventId() == null ? "unknown id" : event.eventId().toString();
            throw new MalformedEventException("Missing or invalid " + field + " (event " + id + ")", null);
        }
    }
}
