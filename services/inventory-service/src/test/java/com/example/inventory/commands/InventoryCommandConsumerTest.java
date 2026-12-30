package com.example.inventory.commands;

import com.example.inventory.stock.InventoryRepository;
import com.example.inventory.stock.StockLevel;
import com.example.inventory.support.Commands;
import com.example.inventory.support.KafkaTestSupport;
import com.example.inventory.support.PostgresTestConfig;
import com.example.inventory.support.RedpandaTestConfig;
import com.example.messaging.MessagingTime;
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

import static com.example.inventory.support.Commands.item;
import static com.example.inventory.support.Commands.sku;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The whole path through a real PostgreSQL and a real Redpanda broker: a command on inventory.commands is applied
 * and the resulting event appears on inventory.events. Backoff is shortened so retries take milliseconds.
 */
@SpringBootTest(properties = {
        "outbox.relay.poll-interval=100ms",
        "messaging.consumer.retry.max-retries=3",
        "messaging.consumer.retry.initial-interval=50ms",
        "messaging.consumer.retry.max-interval=200ms",
        "messaging.dedup.purge.enabled=false"
})
@Import({PostgresTestConfig.class, RedpandaTestConfig.class})
class InventoryCommandConsumerTest {

    private static final String COMMANDS = "inventory.commands";
    private static final String EVENTS = "inventory.events";
    private static final String GROUP = "inventory-service";

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private InventoryRepository inventory;

    @Autowired
    private RedpandaContainer redpanda;

    @Autowired
    private MeterRegistry meters;

    @Test
    void reservesStockAndPublishesStockReserved() throws Exception {
        String sku = stocked("WIDGET", 10);
        UUID orderId = UUID.randomUUID();

        send(Commands.reserve(orderId, item(sku, 3)));

        List<ConsumerRecord<String, String>> events = eventsFor(orderId, 1, Duration.ZERO);
        assertThat(JsonPath.<String>read(events.get(0).value(), "$.eventType")).isEqualTo("StockReserved");
        assertThat(events.get(0).key()).as("keyed by order id").isEqualTo(orderId.toString());
        assertThat(JsonPath.<String>read(events.get(0).value(), "$.orderId")).isEqualTo(orderId.toString());
        assertThat(JsonPath.<String>read(events.get(0).value(), "$.items[0].sku")).isEqualTo(sku);
        assertThat(JsonPath.<Integer>read(events.get(0).value(), "$.items[0].quantity")).isEqualTo(3);
        assertThat(KafkaTestSupport.header(events.get(0), "event-type")).isEqualTo("StockReserved");
        assertThat(inventory.findStock(sku).orElseThrow()).isEqualTo(new StockLevel(sku, 7, 3));
    }

    @Test
    void publishesStockReservationFailedWithTheReasonWhenStockIsShort() throws Exception {
        String sku = stocked("RARE", 1);
        UUID orderId = UUID.randomUUID();

        send(Commands.reserve(orderId, item(sku, 5)));

        List<ConsumerRecord<String, String>> events = eventsFor(orderId, 1, Duration.ZERO);
        assertThat(JsonPath.<String>read(events.get(0).value(), "$.eventType")).isEqualTo("StockReservationFailed");
        assertThat(JsonPath.<String>read(events.get(0).value(), "$.reason")).contains(sku + " (requested 5, available 1)");
        assertThat(inventory.findStock(sku).orElseThrow()).as("nothing was held").isEqualTo(new StockLevel(sku, 1, 0));
    }

    @Test
    void releasesStockAndPublishesStockReleased() throws Exception {
        String sku = stocked("WIDGET", 10);
        UUID orderId = UUID.randomUUID();

        send(Commands.reserve(orderId, item(sku, 4)));
        send(Commands.release(orderId));

        List<ConsumerRecord<String, String>> events = eventsFor(orderId, 2, Duration.ZERO);
        assertThat(events).extracting(r -> (String) JsonPath.read(r.value(), "$.eventType"))
                .containsExactly("StockReserved", "StockReleased");
        assertThat(inventory.findStock(sku).orElseThrow()).isEqualTo(new StockLevel(sku, 10, 0));
    }

    @Test
    void aRedeliveredCommandProducesNoMoreEventsAndHoldsTheStockOnce() throws Exception {
        String sku = stocked("WIDGET", 10);
        UUID orderId = UUID.randomUUID();
        InventoryCommand command = Commands.reserve(orderId, item(sku, 2));
        double duplicatesBefore = outcome("DUPLICATE");

        send(command);
        send(command);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(outcome("DUPLICATE") - duplicatesBefore).isEqualTo(1.0));
        assertThat(eventsFor(orderId, 1, Duration.ofSeconds(3))).as("one reservation, not two").hasSize(1);
        assertThat(inventory.findStock(sku).orElseThrow()).isEqualTo(new StockLevel(sku, 8, 2));
    }

    @Test
    void aMalformedCommandIsDeadLetteredAndTheNextCommandStillRuns() throws Exception {
        String poisonKey = "malformed-" + UUID.randomUUID();
        String sku = stocked("WIDGET", 10);
        UUID orderId = UUID.randomUUID();

        kafka.send(COMMANDS, poisonKey, "this is not json").get(10, TimeUnit.SECONDS);
        send(Commands.reserve(orderId, item(sku, 1)));

        List<ConsumerRecord<String, String>> deadLetters = KafkaTestSupport.read(redpanda.getBootstrapServers(),
                COMMANDS + ".DLT", record -> poisonKey.equals(record.key()), 1, Duration.ofSeconds(30), Duration.ofSeconds(1));
        assertThat(deadLetters).hasSize(1);
        assertThat(deadLetters.get(0).value()).as("the original message, untouched").isEqualTo("this is not json");
        assertThat(KafkaTestSupport.header(deadLetters.get(0), "kafka_dlt-exception-stacktrace")).contains("MalformedCommandException");

        assertThat(eventsFor(orderId, 1, Duration.ZERO)).hasSize(1);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(KafkaTestSupport.lag(redpanda.getBootstrapServers(), GROUP, COMMANDS))
                        .as("the dead-lettered command is committed, so a restart will not replay it").isZero());
    }

    @Test
    void anUnknownCommandTypeIsDeadLetteredNotSilentlyDropped() throws Exception {
        UUID orderId = UUID.randomUUID();
        String body = "{\"commandId\":\"" + UUID.randomUUID() + "\",\"commandType\":\"MoveStock\",\"orderId\":\"" + orderId + "\"}";

        kafka.send(COMMANDS, orderId.toString(), body).get(10, TimeUnit.SECONDS);

        List<ConsumerRecord<String, String>> deadLetters = KafkaTestSupport.read(redpanda.getBootstrapServers(),
                COMMANDS + ".DLT", record -> orderId.toString().equals(record.key()), 1, Duration.ofSeconds(30), Duration.ofSeconds(1));
        assertThat(deadLetters).hasSize(1);
        assertThat(KafkaTestSupport.header(deadLetters.get(0), "kafka_dlt-exception-stacktrace")).contains("Unknown command type 'MoveStock'");
    }

    private String stocked(String name, int available) {
        String sku = sku(name);
        inventory.setAvailable(sku, available, "olga", MessagingTime.now());
        return sku;
    }

    private void send(InventoryCommand command) throws Exception {
        kafka.send(COMMANDS, command.orderId().toString(), Commands.json(command)).get(10, TimeUnit.SECONDS);
    }

    /** The events published for one order, found by the order id they are keyed by. */
    private List<ConsumerRecord<String, String>> eventsFor(UUID orderId, int expected, Duration extraListen) {
        return KafkaTestSupport.read(redpanda.getBootstrapServers(), EVENTS,
                record -> orderId.toString().equals(record.key()), expected, Duration.ofSeconds(30), extraListen);
    }

    private double outcome(String outcome) {
        return meters.counter("inventory.commands", "outcome", outcome).count();
    }
}
