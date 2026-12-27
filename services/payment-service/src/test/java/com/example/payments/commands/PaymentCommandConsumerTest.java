package com.example.payments.commands;

import com.example.payments.support.Commands;
import com.example.payments.support.KafkaTestSupport;
import com.example.payments.support.PostgresTestConfig;
import com.example.payments.support.RedpandaTestConfig;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.redpanda.RedpandaContainer;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The whole path through a real PostgreSQL and a real Redpanda broker: a command on payment.commands is applied
 * and the resulting events appear on payment.events. Backoff is shortened so retries take milliseconds.
 */
@SpringBootTest(properties = {
        "outbox.relay.poll-interval=100ms",
        "messaging.consumer.retry.max-retries=3",
        "messaging.consumer.retry.initial-interval=50ms",
        "messaging.consumer.retry.max-interval=200ms",
        "messaging.dedup.purge.enabled=false"
})
@Import({PostgresTestConfig.class, RedpandaTestConfig.class})
class PaymentCommandConsumerTest {

    private static final String COMMANDS = "payment.commands";
    private static final String EVENTS = "payment.events";
    private static final String GROUP = "payment-service";

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private RedpandaContainer redpanda;

    @Autowired
    private MeterRegistry meters;

    @Test
    void authorizesAndThenSettlesAnOrdersPayment() throws Exception {
        UUID orderId = UUID.randomUUID();

        send(Commands.authorize(orderId, "125.50", "USD"));
        List<ConsumerRecord<String, String>> afterAuthorize = eventsFor(orderId, 2, Duration.ZERO);
        send(Commands.settle(orderId));
        List<ConsumerRecord<String, String>> afterSettle = eventsFor(orderId, 3, Duration.ZERO);

        assertThat(types(afterAuthorize)).containsExactly("PaymentCreated", "PaymentAuthorized");
        assertThat(types(afterSettle)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled");
        String paymentId = JsonPath.read(afterSettle.get(0).value(), "$.paymentId");
        assertThat(afterSettle).as("keyed by payment id, so the events of one payment keep their order")
                .extracting(ConsumerRecord::key).containsOnly(paymentId);
        assertThat(afterSettle).extracting(r -> (String) JsonPath.read(r.value(), "$.merchantReference")).containsOnly(orderId.toString());
        assertThat(JsonPath.<String>read(afterSettle.get(2).value(), "$.amount")).isEqualTo("125.5000");
    }

    @Test
    void voidsAnAuthorizedPayment() throws Exception {
        UUID orderId = UUID.randomUUID();

        send(Commands.authorize(orderId, "40", "EUR"));
        // A void that overtakes the call to the provider cancels it, and then there is no authorization to see.
        eventsFor(orderId, 2, Duration.ZERO);
        send(Commands.voidPayment(orderId));

        assertThat(types(eventsFor(orderId, 3, Duration.ZERO)))
                .containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentVoided");
    }

    @Test
    void declinesAnAmountOverTheLimitAndPublishesTheReason() throws Exception {
        UUID orderId = UUID.randomUUID();

        send(Commands.authorize(orderId, "25000", "USD"));

        List<ConsumerRecord<String, String>> events = eventsFor(orderId, 2, Duration.ZERO);
        assertThat(types(events)).containsExactly("PaymentCreated", "PaymentDeclined");
        assertThat(JsonPath.<String>read(events.get(1).value(), "$.reason")).contains("authorization limit of 10000.00");
    }

    @Test
    void aRedeliveredCommandProducesNoMoreEvents() throws Exception {
        UUID orderId = UUID.randomUUID();
        PaymentCommand command = Commands.authorize(orderId, "60", "USD");
        double duplicatesBefore = outcome("DUPLICATE");

        send(command);
        send(command);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(outcome("DUPLICATE") - duplicatesBefore).isEqualTo(1.0));
        List<ConsumerRecord<String, String>> events = eventsFor(orderId, 2, Duration.ofSeconds(3));
        assertThat(types(events)).as("one payment, not two").containsExactly("PaymentCreated", "PaymentAuthorized");
    }

    @Test
    void aMalformedCommandIsDeadLetteredAndTheNextCommandStillRuns() throws Exception {
        String poisonKey = "malformed-" + UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        kafka.send(COMMANDS, poisonKey, "this is not json").get(10, TimeUnit.SECONDS);
        send(Commands.authorize(orderId, "15", "USD"));

        List<ConsumerRecord<String, String>> deadLetters = KafkaTestSupport.read(redpanda.getBootstrapServers(),
                COMMANDS + ".DLT", record -> poisonKey.equals(record.key()), 1, Duration.ofSeconds(30), Duration.ofSeconds(1));
        assertThat(deadLetters).hasSize(1);
        assertThat(deadLetters.get(0).value()).as("the original message, untouched").isEqualTo("this is not json");
        assertThat(KafkaTestSupport.header(deadLetters.get(0), "kafka_dlt-exception-stacktrace")).contains("MalformedCommandException");

        assertThat(types(eventsFor(orderId, 2, Duration.ZERO))).containsExactly("PaymentCreated", "PaymentAuthorized");
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(KafkaTestSupport.lag(redpanda.getBootstrapServers(), GROUP, COMMANDS))
                        .as("the dead-lettered command is committed, so a restart will not replay it").isZero());
    }

    @Test
    void anUnknownCommandTypeIsDeadLetteredNotSilentlyDropped() throws Exception {
        UUID orderId = UUID.randomUUID();
        String body = "{\"commandId\":\"" + UUID.randomUUID() + "\",\"commandType\":\"FreezePayment\",\"orderId\":\"" + orderId + "\"}";

        kafka.send(COMMANDS, orderId.toString(), body).get(10, TimeUnit.SECONDS);

        List<ConsumerRecord<String, String>> deadLetters = KafkaTestSupport.read(redpanda.getBootstrapServers(),
                COMMANDS + ".DLT", record -> orderId.toString().equals(record.key()), 1, Duration.ofSeconds(30), Duration.ofSeconds(1));
        assertThat(deadLetters).hasSize(1);
        assertThat(KafkaTestSupport.header(deadLetters.get(0), "kafka_dlt-exception-stacktrace")).contains("Unknown command type 'FreezePayment'");
    }

    private void send(PaymentCommand command) throws Exception {
        kafka.send(COMMANDS, command.orderId().toString(), Commands.json(command)).get(10, TimeUnit.SECONDS);
    }

    /** The events published for one order's payment, found by the order id the payment carries as its merchant reference. */
    private List<ConsumerRecord<String, String>> eventsFor(UUID orderId, int expected, Duration extraListen) {
        return KafkaTestSupport.read(redpanda.getBootstrapServers(), EVENTS,
                record -> orderId.toString().equals(JsonPath.read(record.value(), "$.merchantReference")),
                expected, Duration.ofSeconds(30), extraListen);
    }

    private static List<String> types(List<ConsumerRecord<String, String>> events) {
        return events.stream().map(r -> (String) JsonPath.read(r.value(), "$.eventType")).toList();
    }

    private double outcome(String outcome) {
        return meters.counter("payments.commands", "outcome", outcome).count();
    }
}
