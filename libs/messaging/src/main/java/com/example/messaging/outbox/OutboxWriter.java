package com.example.messaging.outbox;

import com.example.messaging.MessagingTime;
import com.example.observability.Traces;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Writes a message to the outbox.
 *
 * The write must join the transaction that changes the state the message describes, so the message exists
 * if and only if the change committed. {@link Propagation#MANDATORY} enforces that: calling this outside a
 * transaction fails immediately instead of silently reintroducing a dual write.
 */
public class OutboxWriter {

    private final OutboxRepository repository;
    private final ObjectMapper objectMapper;
    private final Traces traces;

    public OutboxWriter(OutboxRepository repository, ObjectMapper objectMapper, Traces traces) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.traces = traces;
    }

    /**
     * @param eventId   the message's identity; put the same id in the payload so consumers can deduplicate
     * @param topic     where the relay will publish it
     * @param key       Kafka message key; messages with one key keep their order
     * @param eventType the message type, also sent as the {@code event-type} header
     * @param payload   serialized to JSON as it is passed in
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(UUID eventId, String topic, UUID key, String eventType, Object payload) {
        repository.insert(eventId, key, topic, eventType, serialize(eventType, payload), traces.current(), MessagingTime.now());
    }

    private String serialize(String eventType, Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize " + eventType + " message", ex);
        }
    }
}
