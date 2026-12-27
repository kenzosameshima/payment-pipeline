package com.example.messaging.outbox;

import com.example.observability.Traces;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KafkaOutboxPublisherTest {

    /** The producer gives up looking for the broker before there is a send to wait for, so send() itself throws. */
    @Test
    void reportsABrokerThatCannotBeReachedAsAFailedPublish() {
        DefaultKafkaProducerFactory<String, String> producers = new DefaultKafkaProducerFactory<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:1",
                ProducerConfig.MAX_BLOCK_MS_CONFIG, 200,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        OutboxPublisher publisher = new KafkaOutboxPublisher(new KafkaTemplate<>(producers), Traces.NONE,
                new OutboxProperties(10, Duration.ofSeconds(5), Duration.ofHours(24)));
        try {
            assertThatThrownBy(() -> publisher.publish(new OutboxRecord(1, UUID.randomUUID(), UUID.randomUUID(),
                    "payment.events", "PaymentCreated", "{}", null, OffsetDateTime.now())))
                    .isInstanceOf(OutboxPublishException.class);
        } finally {
            producers.destroy();
        }
    }
}
