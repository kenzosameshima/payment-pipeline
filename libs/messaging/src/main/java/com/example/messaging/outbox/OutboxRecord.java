package com.example.messaging.outbox;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * One row of the outbox.
 *
 * @param id        relay order
 * @param eventId   stable identity of the message; consumers deduplicate on it
 * @param key       Kafka message key (messages with one key keep their order)
 * @param topic     where the relay publishes it
 * @param eventType the message type, also sent as a header
 * @param payload   JSON, forwarded verbatim
 * @param traceparent the trace it was written in; null if there was none
 */
public record OutboxRecord(
        long id,
        UUID eventId,
        UUID key,
        String topic,
        String eventType,
        String payload,
        String traceparent,
        OffsetDateTime createdAt) {
}
