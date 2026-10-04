package com.example.messaging.outbox;

import com.example.messaging.support.KafkaTestSupport;
import com.example.messaging.support.PostgresTestConfig;
import com.example.messaging.support.RedpandaTestConfig;
import com.example.messaging.testapp.MessagingTestApplication;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.redpanda.RedpandaContainer;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The relay against a real PostgreSQL and a real broker: messages written in a transaction reach the
 * topic they were addressed to, keyed, in order, with headers, and are never sent again once acknowledged.
 */
@SpringBootTest(classes = MessagingTestApplication.class, properties = "spring.kafka.listener.auto-startup=false")
@Import({PostgresTestConfig.class, RedpandaTestConfig.class})
class OutboxRelayKafkaTest {

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private RedpandaContainer redpanda;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void forwardsEachMessageToItsOwnTopicKeyedAndInOrder() {
        String commands = "relay.commands." + UUID.randomUUID();
        String events = "relay.events." + UUID.randomUUID();
        UUID orderOne = UUID.randomUUID();
        UUID orderTwo = UUID.randomUUID();

        // Two messages for one key on one topic, and one for another key on another topic.
        write(commands, orderOne, "AuthorizePayment", "{\"step\":1}");
        write(commands, orderOne, "SettlePayment", "{\"step\":2}");
        write(events, orderTwo, "StockReserved", "{\"step\":3}");

        List<ConsumerRecord<String, String>> onCommands = read(commands, orderOne, 2, Duration.ZERO);
        List<ConsumerRecord<String, String>> onEvents = read(events, orderTwo, 1, Duration.ZERO);

        assertThat(onCommands).extracting(ConsumerRecord::value).containsExactly("{\"step\":1}", "{\"step\":2}");
        assertThat(onCommands).extracting(r -> KafkaTestSupport.header(r, "event-type"))
                .containsExactly("AuthorizePayment", "SettlePayment");
        assertThat(onCommands).extracting(ConsumerRecord::key).containsOnly(orderOne.toString());
        assertThat(onEvents).extracting(ConsumerRecord::value).containsExactly("{\"step\":3}");
        assertThat(onEvents).extracting(r -> KafkaTestSupport.header(r, "event-type")).containsExactly("StockReserved");
        assertThat(onCommands).allSatisfy(record -> assertThat(KafkaTestSupport.header(record, "event-id")).isNotBlank());
    }

    @Test
    void marksMessagesPublishedAndNeverSendsThemAgain() {
        String topic = "relay.once." + UUID.randomUUID();
        UUID key = UUID.randomUUID();
        write(topic, key, "Created", "{\"n\":1}");
        write(topic, key, "Settled", "{\"n\":2}");

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM outbox_events WHERE topic = ? AND published_at IS NULL", Long.class, topic)).isZero());

        // Many relay cycles (100 ms apart) pass while we keep listening.
        List<ConsumerRecord<String, String>> records = read(topic, key, 2, Duration.ofSeconds(3));

        assertThat(records).as("exactly one record per message, no re-sends").hasSize(2);
    }

    private void write(String topic, UUID key, String type, String payload) {
        // A parsed tree serializes as exactly this JSON, so the test controls the bytes that travel.
        JsonNode tree = readTree(payload);
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                writer.record(UUID.randomUUID(), topic, key, type, tree));
    }

    private JsonNode readTree(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    private List<ConsumerRecord<String, String>> read(String topic, UUID key, int expected, Duration extraListen) {
        return KafkaTestSupport.read(redpanda.getBootstrapServers(), topic,
                record -> key.toString().equals(record.key()), expected, Duration.ofSeconds(30), extraListen);
    }
}
