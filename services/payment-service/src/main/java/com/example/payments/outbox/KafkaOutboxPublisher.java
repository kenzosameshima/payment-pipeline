package com.example.payments.outbox;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publishes to Kafka keyed by payment id, so all events of one payment land on one partition and
 * are consumed in the order they were written. The event id and type are also sent as headers so a
 * consumer can deduplicate and route without parsing the body.
 */
@Component
public class KafkaOutboxPublisher implements OutboxPublisher {

    static final String EVENT_ID_HEADER = "event-id";
    static final String EVENT_TYPE_HEADER = "event-type";

    private final KafkaTemplate<String, String> kafka;
    private final OutboxProperties properties;

    public KafkaOutboxPublisher(KafkaTemplate<String, String> kafka, OutboxProperties properties) {
        this.kafka = kafka;
        this.properties = properties;
    }

    @Override
    public void publish(OutboxEvent event) {
        ProducerRecord<String, String> record = new ProducerRecord<>(
                properties.topic(), event.getAggregateId().toString(), event.getPayload());
        record.headers().add(EVENT_ID_HEADER, bytes(event.getEventId().toString()));
        record.headers().add(EVENT_TYPE_HEADER, bytes(event.getEventType()));

        try {
            kafka.send(record).get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new OutboxPublishException("Interrupted while publishing event " + event.getEventId(), ex);
        } catch (ExecutionException | TimeoutException ex) {
            throw new OutboxPublishException("Broker did not acknowledge event " + event.getEventId(), ex);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
