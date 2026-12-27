package com.example.messaging.outbox;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publishes to Kafka keyed by the outbox row's key, so all messages with one key land on one partition and
 * are consumed in the order they were written. The event id and type are also sent as headers so a
 * consumer can deduplicate and route without parsing the body.
 */
public class KafkaOutboxPublisher implements OutboxPublisher {

    public static final String EVENT_ID_HEADER = "event-id";
    public static final String EVENT_TYPE_HEADER = "event-type";

    private final KafkaTemplate<String, String> kafka;
    private final OutboxProperties properties;

    public KafkaOutboxPublisher(KafkaTemplate<String, String> kafka, OutboxProperties properties) {
        this.kafka = kafka;
        this.properties = properties;
    }

    @Override
    public void publish(OutboxRecord record) {
        ProducerRecord<String, String> message = new ProducerRecord<>(record.topic(), record.key().toString(), record.payload());
        message.headers().add(EVENT_ID_HEADER, bytes(record.eventId().toString()));
        message.headers().add(EVENT_TYPE_HEADER, bytes(record.eventType()));

        try {
            kafka.send(message).get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new OutboxPublishException("Interrupted while publishing event " + record.eventId(), ex);
        } catch (ExecutionException | TimeoutException ex) {
            throw new OutboxPublishException("Broker did not acknowledge event " + record.eventId(), ex);
        } catch (KafkaException | org.apache.kafka.common.KafkaException ex) {
            // send() itself throws when it fails before there is anything to wait for, e.g. no metadata within max.block.ms.
            throw new OutboxPublishException("Could not send event " + record.eventId(), ex);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
