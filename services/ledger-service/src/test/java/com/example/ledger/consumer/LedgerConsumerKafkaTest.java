package com.example.ledger.consumer;

import com.example.ledger.event.PaymentEventParser;
import com.example.ledger.ledger.Balance;
import com.example.ledger.ledger.LedgerRepository;
import com.example.ledger.ledger.LedgerService;
import com.example.ledger.support.Events;
import com.example.ledger.support.KafkaTestSupport;
import com.example.ledger.support.PostgresTestConfig;
import com.example.ledger.support.RedpandaTestConfig;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.testcontainers.redpanda.RedpandaContainer;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * The consumer against a real PostgreSQL and a real Redpanda broker: what happens to a message from the
 * moment it is on the topic. Backoff is shortened so retries take milliseconds. Tests share the broker
 * and database, so each uses its own payments, currency and message keys.
 */
@SpringBootTest(properties = {
        "messaging.consumer.retry.max-retries=3",
        "messaging.consumer.retry.initial-interval=50ms",
        "messaging.consumer.retry.max-interval=200ms",
        "messaging.dedup.purge.enabled=false"
})
@Import({PostgresTestConfig.class, RedpandaTestConfig.class})
class LedgerConsumerKafkaTest {

    private static final String TOPIC = "payment.events";
    private static final String DEAD_LETTER_TOPIC = "payment.events.DLT";
    private static final String GROUP = "ledger-service";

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

    @MockitoSpyBean
    private LedgerService ledger;

    @MockitoSpyBean
    private PaymentEventParser parser;

    @Test
    void appliesASettlementPublishedToKafka() throws Exception {
        String currency = Events.randomCurrency();
        UUID paymentId = UUID.randomUUID();

        send(paymentId.toString(), Events.settledJson(UUID.randomUUID(), paymentId, "125.5000", currency));

        awaitBalance(currency, "125.5", 1);
    }

    @Test
    void countsADuplicateDeliveryOnce() throws Exception {
        String currency = Events.randomCurrency();
        UUID paymentId = UUID.randomUUID();
        String message = Events.settledJson(UUID.randomUUID(), paymentId, "80", currency);
        double duplicatesBefore = outcome("duplicate");

        send(paymentId.toString(), message);
        send(paymentId.toString(), message);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(outcome("duplicate") - duplicatesBefore).isEqualTo(1.0));
        awaitBalance(currency, "80", 1);
    }

    @Test
    void ignoresEventsThatAreNotSettlements() throws Exception {
        UUID paymentId = UUID.randomUUID();
        double ignoredBefore = outcome("ignored");

        send(paymentId.toString(), Events.json(UUID.randomUUID(), "PaymentAuthorized", paymentId, "10", "USD"));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(outcome("ignored") - ignoredBefore).isEqualTo(1.0));
    }

    @Test
    void aMalformedMessageGoesStraightToTheDeadLetterTopicWithoutRetries() throws Exception {
        String key = "malformed-" + UUID.randomUUID();
        String body = "this is not json " + key;
        String currency = Events.randomCurrency();
        UUID laterPayment = UUID.randomUUID();

        send(key, body);
        send(laterPayment.toString(), Events.settledJson(UUID.randomUUID(), laterPayment, "5", currency));

        List<ConsumerRecord<String, String>> deadLetters = deadLettersFor(key);
        assertThat(deadLetters).hasSize(1);
        ConsumerRecord<String, String> deadLetter = deadLetters.get(0);
        assertThat(deadLetter.value()).as("the original message, untouched").isEqualTo(body);
        assertThat(KafkaTestSupport.header(deadLetter, "kafka_dlt-original-topic")).isEqualTo(TOPIC);
        // The exception headers name the wrapper Spring puts around listener errors; the stack trace has the cause.
        assertThat(KafkaTestSupport.header(deadLetter, "kafka_dlt-exception-stacktrace"))
                .contains("MalformedEventException")
                .contains("not a valid payment event");

        verify(parser, times(1)).parse(body);
        awaitBalance(currency, "5", 1);
    }

    @Test
    void aTransientFailureIsRetriedAndThenAppliedOnce() throws Exception {
        String currency = Events.randomCurrency();
        UUID paymentId = UUID.randomUUID();
        double failuresBefore = failedAttempts();
        double deadLetteredBefore = deadLettered();
        doThrow(new TransientDataAccessResourceException("database blip"))
                .doThrow(new TransientDataAccessResourceException("database blip"))
                .doCallRealMethod()
                .when(ledgerTarget()).handle(any());

        send(paymentId.toString(), Events.settledJson(UUID.randomUUID(), paymentId, "33", currency));

        awaitBalance(currency, "33", 1);
        assertThat(failedAttempts() - failuresBefore)
                .as("two failed attempts, then success").isEqualTo(2.0);
        assertThat(deadLettered() - deadLetteredBefore).isZero();
    }

    @Test
    void aPersistentFailureIsDeadLetteredAfterTheRetriesAndLaterEventsStillFlow() throws Exception {
        String currency = Events.randomCurrency();
        UUID poisoned = UUID.randomUUID();
        UUID healthy = UUID.randomUUID();
        double failuresBefore = failedAttempts();
        doThrow(new IllegalStateException("cannot apply this event"))
                .when(ledgerTarget()).handle(argThat(event -> event != null && event.paymentId().equals(poisoned)));

        send(poisoned.toString(), Events.settledJson(UUID.randomUUID(), poisoned, "999", currency));
        send(healthy.toString(), Events.settledJson(UUID.randomUUID(), healthy, "7", currency));

        List<ConsumerRecord<String, String>> deadLetters = deadLettersFor(poisoned.toString());
        assertThat(deadLetters).hasSize(1);
        assertThat(KafkaTestSupport.header(deadLetters.get(0), "kafka_dlt-exception-stacktrace")).contains("cannot apply this event");

        awaitBalance(currency, "7", 1);
        assertThat(repository.balances().stream().filter(b -> b.currency().equals(currency)).findFirst())
                .as("the dead-lettered settlement never reached the balance")
                .get().extracting(Balance::total).satisfies(total -> assertThat(total).isEqualByComparingTo("7"));
        assertThat(failedAttempts() - failuresBefore)
                .as("the first attempt plus three retries").isEqualTo(4.0);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(KafkaTestSupport.lag(redpanda.getBootstrapServers(), GROUP, TOPIC))
                        .as("the dead-lettered record is committed, so a restart will not replay it").isZero());
    }

    private LedgerService ledgerTarget() {
        // Stub the spy behind the transactional proxy; the listener reaches it through the proxy.
        return AopTestUtils.getUltimateTargetObject(ledger);
    }

    private void send(String key, String value) throws Exception {
        kafka.send(TOPIC, key, value).get(10, TimeUnit.SECONDS);
    }

    private List<ConsumerRecord<String, String>> deadLettersFor(String key) {
        return KafkaTestSupport.read(redpanda.getBootstrapServers(), DEAD_LETTER_TOPIC,
                record -> key.equals(record.key()), 1, Duration.ofSeconds(30), Duration.ofSeconds(2));
    }

    private double failedAttempts() {
        return meters.counter("messaging.consumer.attempt.failures", "topic", TOPIC).count();
    }

    private double deadLettered() {
        return meters.counter("messaging.consumer.dead.lettered", "topic", TOPIC).count();
    }

    private double outcome(String outcome) {
        return meters.counter("ledger.events", "outcome", outcome).count();
    }

    private void awaitBalance(String currency, String total, long entries) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            Balance balance = repository.balances().stream().filter(b -> b.currency().equals(currency)).findFirst().orElse(null);
            assertThat(balance).isNotNull();
            assertThat(balance.total()).isEqualByComparingTo(total);
            assertThat(balance.entries()).isEqualTo(entries);
        });
    }
}
