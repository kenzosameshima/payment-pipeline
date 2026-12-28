package com.example.messaging.outbox;

import com.example.observability.Traces;
import io.micrometer.tracing.Span;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Publishes to Kafka keyed by the outbox row's key, so all messages with one key land on one partition and
 * are consumed in the order they were written. The event id and type are also sent as headers so a
 * consumer can deduplicate and route without parsing the body. Publishing is a step of the trace the event was written in,
 * and the {@code traceparent} header lets the consumer continue it.
 */
public class KafkaOutboxPublisher implements OutboxPublisher {

    public static final String EVENT_ID_HEADER = "event-id";
    public static final String EVENT_TYPE_HEADER = "event-type";

    private final KafkaTemplate<String, String> kafka;
    private final Traces traces;
    private final OutboxProperties properties;

    public KafkaOutboxPublisher(KafkaTemplate<String, String> kafka, Traces traces, OutboxProperties properties) {
        this.kafka = kafka;
        this.traces = traces;
        this.properties = properties;
    }

    /** The step in the trace is the sending; it does not include the wait for the broker. */
    @Override
    public CompletableFuture<Void> publish(OutboxRecord record) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        try {
            traces.resume(record.traceparent(), record.topic() + " publish", Span.Kind.PRODUCER, () -> send(record, result));
        } catch (RuntimeException ex) {
            // send() itself throws when it fails before there is anything to wait for, e.g. no metadata within max.block.ms.
            result.completeExceptionally(new OutboxPublishException("Could not send event " + record.eventId(), ex));
        }
        return result.orTimeout(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
    }

    private void send(OutboxRecord record, CompletableFuture<Void> result) {
        ProducerRecord<String, String> message = new ProducerRecord<>(record.topic(), record.key().toString(), record.payload());
        message.headers().add(EVENT_ID_HEADER, bytes(record.eventId().toString()));
        message.headers().add(EVENT_TYPE_HEADER, bytes(record.eventType()));
        String traceparent = traces.current();
        if (traceparent != null) {
            message.headers().add(Traces.TRACEPARENT, bytes(traceparent));
        }

        kafka.send(message).whenComplete((sent, ex) -> {
            if (ex == null) {
                result.complete(null);
            } else {
                result.completeExceptionally(new OutboxPublishException("Broker did not acknowledge event " + record.eventId(), ex));
            }
        });
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
