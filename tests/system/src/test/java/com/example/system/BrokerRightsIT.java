package com.example.system;

import com.example.system.support.Orders;
import com.example.system.support.Pipeline;
import com.example.system.support.PipelineExtension;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.GroupAuthorizationException;
import org.apache.kafka.common.errors.SaslAuthenticationException;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What somebody could do on the broker who has taken over a service. That the services can do their work, every other test shows. */
@ExtendWith(PipelineExtension.class)
class BrokerRightsIT {

    @ParameterizedTest
    @CsvSource({
            // Only the order service may command, and only the service that did something may say so.
            "payment-service, payment.commands", "inventory-service, payment.commands", "ledger-service, payment.commands",
            "payment-service, inventory.commands", "inventory-service, inventory.commands", "ledger-service, inventory.commands",
            "order-service, payment.events", "inventory-service, payment.events", "ledger-service, payment.events",
            "order-service, inventory.events", "payment-service, inventory.events", "ledger-service, inventory.events",
            // Dead letters of a topic it does not read.
            "ledger-service, payment.commands.DLT"})
    void aServiceCannotSpeakForAnother(String service, String topic, Pipeline pipeline) {
        try (var producer = new KafkaProducer<>(client(pipeline, service), new StringSerializer(), new StringSerializer())) {
            assertThatThrownBy(() -> producer.send(new ProducerRecord<>(topic, "key", "{}")).get(20, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(TopicAuthorizationException.class);
        }
    }

    @ParameterizedTest
    @CsvSource({"ledger-service, payment.commands", "inventory-service, payment.events", "payment-service, inventory.events",
            "order-service, payment.events.DLT"})
    void aServiceReadsOnlyWhatItHandles(String service, String topic, Pipeline pipeline) {
        try (var consumer = consumer(client(pipeline, service))) {
            consumer.assign(List.of(new TopicPartition(topic, 0)));
            consumer.seekToBeginning(consumer.assignment());
            assertThatThrownBy(() -> consumer.poll(Duration.ofSeconds(20))).isInstanceOf(TopicAuthorizationException.class);
        }
    }

    @Test
    void aServiceCannotTakeMessagesFromAnother(Pipeline pipeline) {
        Map<String, Object> settings = client(pipeline, "ledger-service");
        settings.put("group.id", "order-service");
        try (var consumer = consumer(settings)) {
            consumer.subscribe(List.of("payment.events"));
            assertThatThrownBy(() -> consumer.poll(Duration.ofSeconds(20))).isInstanceOf(GroupAuthorizationException.class);
        }
    }

    @Test
    void aServiceCannotManageTheBroker(Pipeline pipeline) {
        try (Admin admin = Admin.create(client(pipeline, "order-service"))) {
            assertThatThrownBy(() -> admin.createTopics(List.of(new NewTopic("more", 1, (short) 1))).all().get(20, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(AuthorizationException.class);
            assertThatThrownBy(() -> admin.deleteTopics(List.of("payment.commands")).all().get(20, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(AuthorizationException.class);
        }
    }

    @Test
    void aWrongPasswordIsRefused(Pipeline pipeline) {
        Map<String, Object> settings = client(pipeline, "order-service");
        settings.computeIfPresent("sasl.jaas.config", (key, login) -> login.toString().replace("password=\"", "password=\"not "));
        try (Admin admin = Admin.create(settings)) {
            assertThatThrownBy(() -> admin.listTopics().names().get(20, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(SaslAuthenticationException.class);
        }
    }

    @Test
    void nobodyGetsInWithoutLoggingIn(Pipeline pipeline) {
        Map<String, Object> settings = Map.of("bootstrap.servers", pipeline.broker().clientOf("operator").get("bootstrap.servers"),
                "default.api.timeout.ms", 5000, "request.timeout.ms", 4000);
        try (Admin admin = Admin.create(settings)) {
            assertThatThrownBy(() -> admin.listTopics().names().get(20, TimeUnit.SECONDS)).isInstanceOf(Exception.class);
        }
        // The broker is up and the services still work, so it was the login that was missing.
        Orders orders = new Orders(pipeline, 10);
        orders.place(1, "12.50");
        orders.assertConsistent();
    }

    private static Map<String, Object> client(Pipeline pipeline, String user) {
        return new HashMap<>(pipeline.broker().clientOf(user));
    }

    private static KafkaConsumer<String, String> consumer(Map<String, Object> settings) {
        settings.put("enable.auto.commit", false);
        return new KafkaConsumer<>(settings, new StringDeserializer(), new StringDeserializer());
    }
}
