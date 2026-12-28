package com.example.orders.saga;

import com.example.httpsecurity.Caller;
import com.example.orders.api.CreateOrderRequest;
import com.example.orders.api.CreateOrderRequest.ItemRequest;
import com.example.orders.order.OrderService;
import com.example.orders.support.Contracts;
import com.example.orders.support.Events;
import com.example.orders.support.PostgresTestConfig;
import com.example.orders.support.Prices;
import com.example.orders.support.ProducedMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/** Every command the saga sends is the one in contracts/, which its consumer is tested against. */
@SpringBootTest(properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false"
})
@Import(PostgresTestConfig.class)
class ProducedCommandsContractTest {

    private static final String PAYMENT = SagaCommands.PAYMENT_COMMANDS;
    private static final String INVENTORY = SagaCommands.INVENTORY_COMMANDS;

    @Autowired
    private OrderService orders;

    @Autowired
    private OrderSaga saga;

    @Autowired
    private JdbcTemplate jdbc;

    private record Example(String topic, String name) {
    }

    /** Each example, and how to get the saga to send it; the answer is the order it was sent for. */
    private Map<Example, Supplier<Sent>> producers() {
        Map<Example, Supplier<Sent>> producers = new LinkedHashMap<>();
        producers.put(new Example(PAYMENT, "authorize-payment"), () -> new Sent(placed(), "AuthorizePayment"));
        producers.put(new Example(PAYMENT, "settle-payment"), () -> new Sent(awaitingSettlement(), "SettlePayment"));
        producers.put(new Example(PAYMENT, "void-payment"), () -> new Sent(cancelling(), "VoidPayment"));
        producers.put(new Example(PAYMENT, "refund-payment"), () -> new Sent(refunding(), "RefundPayment"));
        producers.put(new Example(INVENTORY, "reserve-stock"), () -> new Sent(awaitingStock(), "ReserveStock"));
        producers.put(new Example(INVENTORY, "release-stock"), () -> new Sent(cancelling(), "ReleaseStock"));
        return producers;
    }

    private record Sent(UUID orderId, String commandType) {
    }

    @BeforeEach
    void setPrices() {
        Prices.set(jdbc, "WIDGET-1", "USD", "50.25");
        Prices.set(jdbc, "GADGET-9", "USD", "25");
    }

    @TestFactory
    Stream<DynamicTest> sendsEveryCommandAsItsExample() {
        return producers().entrySet().stream().map(entry -> dynamicTest(entry.getKey().name(), () -> {
            Sent sent = entry.getValue().get();
            // Looked up by order id: commands are keyed by it, so a participant gets them in order.
            ProducedMessage message = ProducedMessage.of(jdbc, sent.orderId(), sent.commandType());
            message.assertMatches(entry.getKey().topic(), entry.getKey().name(), "commandType",
                    Map.of("commandId", message.eventId(), "orderId", sent.orderId()));
        }));
    }

    @Test
    void everyExampleOfTheCommandTopicsIsCovered() {
        for (String topic : List.of(PAYMENT, INVENTORY)) {
            assertThat(producers().keySet().stream().filter(example -> example.topic().equals(topic)).map(Example::name))
                    .as(topic).containsExactlyInAnyOrderElementsOf(Contracts.names(topic));
        }
    }

    private UUID placed() {
        // Lines out of order and an amount with two decimals: the command carries what was stored.
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new ItemRequest("WIDGET-1", 2), new ItemRequest("GADGET-9", 1)), new BigDecimal("125.50"), "USD");
        return orders.place(new Caller("alice", Set.of()), request, "key-" + UUID.randomUUID()).id();
    }

    private UUID awaitingStock() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        return orderId;
    }

    private UUID awaitingSettlement() {
        UUID orderId = awaitingStock();
        saga.on(Events.stockReserved(orderId));
        return orderId;
    }

    private UUID refunding() {
        UUID orderId = placed();
        UUID paymentId = UUID.randomUUID();
        saga.on(Events.paymentAuthorized(orderId, paymentId));
        saga.on(Events.stockReserved(orderId));
        saga.on(Events.paymentSettled(orderId, paymentId));
        saga.refund(orderId, "olga", "returned");
        return orderId;
    }

    /** A refused settlement undoes both steps. */
    private UUID cancelling() {
        UUID orderId = awaitingSettlement();
        saga.on(Events.paymentSettlementRejected(orderId, "refused"));
        return orderId;
    }
}
