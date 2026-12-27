package com.example.messaging.consumer;

import com.example.messaging.support.KafkaTestSupport;
import com.example.messaging.support.PostgresTestConfig;
import com.example.messaging.support.RedpandaTestConfig;
import com.example.messaging.testapp.MessagingTestApplication;
import com.example.messaging.testapp.TestMessageListener;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.testcontainers.redpanda.RedpandaContainer;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.messaging.testapp.TestMessageListener.GROUP;
import static com.example.messaging.testapp.TestMessageListener.TOPIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Retries, dead letters and committed offsets, against a real broker. Backoff is shortened in
 * application.yml (3 retries, 50 ms doubling to 200 ms).
 */
@SpringBootTest(classes = MessagingTestApplication.class)
@Import({PostgresTestConfig.class, RedpandaTestConfig.class})
class DeadLetterErrorHandlingTest {

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private TestMessageListener listener;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private RedpandaContainer redpanda;

    @Test
    void aTransientFailureIsRetriedAndThenSucceeds() throws Exception {
        String message = "transient-" + UUID.randomUUID();
        AtomicInteger calls = new AtomicInteger();
        double failuresBefore = failures();
        double deadLetteredBefore = deadLettered();
        listener.behaviour = value -> {
            if (value.equals(message) && calls.incrementAndGet() <= 2) {
                throw new TransientDataAccessResourceException("database blip");
            }
        };

        send(message);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(listener.handled).contains(message));
        assertThat(calls.get()).as("two failures, then success").isEqualTo(3);
        assertThat(failures() - failuresBefore).isEqualTo(2.0);
        assertThat(deadLettered() - deadLetteredBefore).isZero();
    }

    @Test
    void aDatabaseOutageLongerThanTheRetriesDoesNotDeadLetterTheMessage() throws Exception {
        String message = "outage-" + UUID.randomUUID();
        AtomicInteger calls = new AtomicInteger();
        double deadLetteredBefore = deadLettered();
        listener.behaviour = value -> {
            if (value.equals(message) && calls.incrementAndGet() <= 8) {
                throw new CannotCreateTransactionException("no connection", new SQLException("connection refused", "08001"));
            }
        };

        send(message);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(listener.handled).contains(message));
        assertThat(calls.get()).as("eight failures, five more than the configured retries, then success").isEqualTo(9);
        assertThat(deadLettered() - deadLetteredBefore).isZero();
    }

    @Test
    void aPersistentFailureIsDeadLetteredAfterTheRetriesAndLaterMessagesStillFlow() throws Exception {
        String poisoned = "poisoned-" + UUID.randomUUID();
        String healthy = "healthy-" + UUID.randomUUID();
        double failuresBefore = failures();
        listener.behaviour = value -> {
            if (value.equals(poisoned)) {
                throw new IllegalStateException("cannot apply this message");
            }
        };

        send(poisoned);
        send(healthy);

        List<ConsumerRecord<String, String>> deadLetters = deadLetters(poisoned);
        assertThat(deadLetters).hasSize(1);
        assertThat(deadLetters.get(0).value()).as("the original message, untouched").isEqualTo(poisoned);
        assertThat(KafkaTestSupport.header(deadLetters.get(0), "kafka_dlt-original-topic")).isEqualTo(TOPIC);
        assertThat(KafkaTestSupport.header(deadLetters.get(0), "kafka_dlt-exception-stacktrace")).contains("cannot apply this message");

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(listener.handled).contains(healthy));
        assertThat(listener.handled).doesNotContain(poisoned);
        assertThat(failures() - failuresBefore).as("the first attempt plus three retries").isEqualTo(4.0);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(KafkaTestSupport.lag(redpanda.getBootstrapServers(), GROUP, TOPIC))
                        .as("the dead-lettered record is committed, so a restart will not replay it").isZero());
    }

    @Test
    void aMalformedMessageIsDeadLetteredWithoutBeingRetried() throws Exception {
        String malformed = "malformed-" + UUID.randomUUID();
        AtomicInteger calls = new AtomicInteger();
        listener.behaviour = value -> {
            if (value.equals(malformed)) {
                calls.incrementAndGet();
                throw new MalformedMessageException("not a valid message", null);
            }
        };

        send(malformed);

        List<ConsumerRecord<String, String>> deadLetters = deadLetters(malformed);
        assertThat(deadLetters).hasSize(1);
        assertThat(KafkaTestSupport.header(deadLetters.get(0), "kafka_dlt-exception-stacktrace")).contains("MalformedMessageException");
        assertThat(calls.get()).as("it can never succeed, so it is not retried").isEqualTo(1);
    }

    private void send(String value) throws Exception {
        kafka.send(TOPIC, UUID.randomUUID().toString(), value).get(10, TimeUnit.SECONDS);
    }

    private List<ConsumerRecord<String, String>> deadLetters(String value) {
        return KafkaTestSupport.read(redpanda.getBootstrapServers(), TOPIC + DeadLetterErrorHandling.DEAD_LETTER_SUFFIX,
                record -> value.equals(record.value()), 1, Duration.ofSeconds(30), Duration.ofSeconds(2));
    }

    private double failures() {
        return meters.counter("messaging.consumer.attempt.failures", "topic", TOPIC).count();
    }

    private double deadLettered() {
        return meters.counter("messaging.consumer.dead.lettered", "topic", TOPIC).count();
    }
}
