package com.example.ledger.consumer;

import com.example.ledger.ledger.LedgerRepository;
import com.example.ledger.support.Events;
import com.example.ledger.support.KafkaTestSupport;
import com.example.ledger.support.PostgresTestConfig;
import com.example.ledger.support.RedpandaTestConfig;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.testcontainers.redpanda.RedpandaContainer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The strongest evidence that the consumer is idempotent: rewind the consumer group to the start of the
 * topic, so every event is delivered again, and show that nothing changes. This is what a rebalance, a
 * crash before an offset commit, or an operator replaying a topic looks like. It has its own context,
 * and therefore its own broker and topic, because it re-reads everything on the topic.
 */
@SpringBootTest(properties = "messaging.dedup.purge.enabled=false")
@Import({PostgresTestConfig.class, RedpandaTestConfig.class})
class LedgerReplayTest {

    private static final String TOPIC = "payment.events";

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private LedgerRepository repository;

    @Autowired
    private RedpandaContainer redpanda;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private KafkaListenerEndpointRegistry registry;

    @Value("${spring.kafka.consumer.group-id}")
    private String group;

    @Test
    void replayingTheWholeTopicChangesNothing() throws Exception {
        String usd = "USD";
        String eur = "EUR";
        publishSettlement("100.50", usd);
        publishSettlement("20.25", usd);
        publishSettlement("9", eur);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(repository.balances()).hasSize(2));
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(count("SELECT count(*) FROM journal_entries")).isEqualTo(3));
        Map<String, Object> before = state();
        assertThat(before.get("usd")).isNotNull();
        double duplicatesBefore = meters.counter("ledger.events", "outcome", "duplicate").count();

        MessageListenerContainer consumer = registry.getListenerContainer("ledger-consumer");
        consumer.stop();
        await().atMost(Duration.ofSeconds(30)).ignoreExceptions().untilAsserted(() ->
                KafkaTestSupport.rewindToBeginning(redpanda.getBootstrapServers(), group, TOPIC));
        consumer.start();

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(meters.counter("ledger.events", "outcome", "duplicate").count() - duplicatesBefore)
                        .as("all three events were delivered a second time").isEqualTo(3.0));
        assertThat(state()).as("balances, entries and the dedup record are exactly as before").isEqualTo(before);
        assertThat(repository.balances()).extracting(b -> b.total().toPlainString())
                .containsExactlyInAnyOrder("120.7500", "9.0000");
    }

    private void publishSettlement(String amount, String currency) throws Exception {
        UUID paymentId = UUID.randomUUID();
        kafka.send(TOPIC, paymentId.toString(), Events.settledJson(UUID.randomUUID(), paymentId, amount, currency))
                .get(10, TimeUnit.SECONDS);
    }

    private Map<String, Object> state() {
        return Map.of(
                "usd", jdbc.queryForObject("SELECT total || '/' || entries FROM balances WHERE currency = 'USD'", String.class),
                "eur", jdbc.queryForObject("SELECT total || '/' || entries FROM balances WHERE currency = 'EUR'", String.class),
                "entries", count("SELECT count(*) FROM journal_entries"),
                "processed", count("SELECT count(*) FROM processed_events"));
    }

    private long count(String sql) {
        return jdbc.queryForObject(sql, Long.class);
    }
}
