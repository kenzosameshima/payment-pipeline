package com.example.inventory.events;

import com.example.inventory.commands.InventoryCommandHandler;
import com.example.inventory.stock.InventoryRepository;
import com.example.inventory.support.Commands;
import com.example.inventory.support.Contracts;
import com.example.inventory.support.PostgresTestConfig;
import com.example.inventory.support.ProducedMessage;
import com.example.messaging.MessagingTime;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.example.inventory.support.Commands.item;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/** Every inventory event published is the one in contracts/, which its consumer is tested against. */
@SpringBootTest(properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class ProducedEventsContractTest {

    private static final String TOPIC = InventoryEvents.TOPIC;

    @Autowired
    private InventoryCommandHandler handler;

    @Autowired
    private InventoryRepository inventory;

    @Autowired
    private JdbcTemplate jdbc;

    private record Sent(UUID orderId, String eventType) {
    }

    /** Each example, and how to get the service to publish it. */
    private Map<String, Supplier<Sent>> producers() {
        Map<String, Supplier<Sent>> producers = new LinkedHashMap<>();
        producers.put("stock-reserved", () -> new Sent(reserve(10), "StockReserved"));
        producers.put("stock-reservation-failed", () -> new Sent(reserve(1), "StockReservationFailed"));
        producers.put("stock-released", () -> new Sent(release(reserve(10)), "StockReleased"));
        producers.put("stock-released-nothing-held", () -> new Sent(release(UUID.randomUUID()), "StockReleased"));
        return producers;
    }

    @TestFactory
    Stream<DynamicTest> publishesEveryEventAsItsExample() {
        return producers().entrySet().stream().map(entry -> dynamicTest(entry.getKey(), () -> {
            Sent sent = entry.getValue().get();
            // Looked up by order id, the message key of every inventory event.
            ProducedMessage message = ProducedMessage.of(jdbc, sent.orderId(), sent.eventType());
            message.assertMatches(TOPIC, entry.getKey(), "eventType",
                    Map.of("eventId", message.eventId(), "orderId", sent.orderId()));
        }));
    }

    @Test
    void everyExampleOfTheTopicIsCovered() {
        assertThat(producers().keySet()).containsExactlyInAnyOrderElementsOf(Contracts.names(TOPIC));
    }

    /** An order for one GADGET-9 and two WIDGET-1, with this many of the second in stock. */
    private UUID reserve(int widgets) {
        inventory.setAvailable("GADGET-9", 10, "olga", MessagingTime.now());
        inventory.setAvailable("WIDGET-1", widgets, "olga", MessagingTime.now());
        UUID orderId = UUID.randomUUID();
        handler.handle(Commands.reserve(orderId, item("GADGET-9", 1), item("WIDGET-1", 2)));
        return orderId;
    }

    private UUID release(UUID orderId) {
        handler.handle(Commands.release(orderId));
        return orderId;
    }
}
