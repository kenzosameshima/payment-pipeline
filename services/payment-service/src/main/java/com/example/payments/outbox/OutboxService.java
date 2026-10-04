package com.example.payments.outbox;

import com.example.payments.domain.Payment;
import com.example.payments.service.Timestamps;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Writes domain events to the outbox.
 *
 * The write must join the transaction that changes the payment, so the event exists if and only if
 * the change committed. {@link Propagation#MANDATORY} enforces that: calling this outside a
 * transaction fails immediately instead of silently reintroducing a dual write.
 */
@Service
public class OutboxService {

    private final OutboxEventRepository repository;
    private final ObjectMapper objectMapper;

    public OutboxService(OutboxEventRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(PaymentEventType type, Payment payment) {
        UUID eventId = UUID.randomUUID();
        OffsetDateTime now = Timestamps.now();
        PaymentEventPayload payload = new PaymentEventPayload(
                eventId,
                type.wireName(),
                now,
                payment.getId(),
                payment.getMerchantReference(),
                payment.getAmount().toPlainString(),
                payment.getCurrency(),
                payment.getStatus().name());

        repository.save(new OutboxEvent(eventId, payment.getId(), type.wireName(), serialize(payload), now));
    }

    private String serialize(PaymentEventPayload payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize " + payload.eventType() + " event", ex);
        }
    }
}
