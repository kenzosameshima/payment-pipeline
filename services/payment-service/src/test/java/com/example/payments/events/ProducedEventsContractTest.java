package com.example.payments.events;

import com.example.payments.commands.PaymentCommand;
import com.example.payments.commands.PaymentCommandHandler;
import com.example.payments.provider.ProviderWorker;
import com.example.payments.support.Commands;
import com.example.payments.support.Contracts;
import com.example.payments.support.PaymentApi;
import com.example.payments.support.PostgresTestConfig;
import com.example.payments.support.ProducedMessage;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.example.httpsecurity.test.TestTokens.as;
import static com.example.payments.support.PaymentApi.paymentIdOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/** Every payment event published is the one in contracts/, which its consumers are tested against. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false",
                "payments.provider.worker.enabled=false"})
@Import(PostgresTestConfig.class)
class ProducedEventsContractTest {

    private static final String TOPIC = PaymentEvents.TOPIC;

    @Autowired
    private PaymentCommandHandler handler;

    @Autowired
    private ProviderWorker worker;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TestRestTemplate anonymous;

    /** An event to look for: the key it is sent with, and the values this run generated for it. */
    private record Sent(UUID key, String eventType, Map<String, UUID> ids) {
    }

    /** Each example, and how to get the service to publish it. */
    private Map<String, Supplier<Sent>> producers() {
        Map<String, Supplier<Sent>> producers = new LinkedHashMap<>();
        producers.put("payment-created", () -> forOrder(authorized(), "PaymentCreated"));
        producers.put("payment-authorized", () -> forOrder(authorized(), "PaymentAuthorized"));
        producers.put("payment-settled", () -> {
            UUID orderId = authorized();
            handle(Commands.settle(orderId));
            return forOrder(orderId, "PaymentSettled");
        });
        producers.put("payment-declined", () -> forOrder(declined(), "PaymentDeclined"));
        producers.put("payment-voided", () -> {
            UUID orderId = authorized();
            handle(Commands.voidPayment(orderId));
            return forOrder(orderId, "PaymentVoided");
        });
        producers.put("payment-voided-after-decline", () -> {
            UUID orderId = declined();
            handle(Commands.voidPayment(orderId));
            return forOrder(orderId, "PaymentVoided");
        });
        producers.put("payment-voided-without-payment", () -> {
            UUID orderId = UUID.randomUUID();
            handle(Commands.voidPayment(orderId));
            // There is no payment to key by, so the order id is the key.
            return new Sent(orderId, "PaymentVoided", Map.of("orderId", orderId));
        });
        producers.put("payment-settlement-rejected", () -> {
            UUID orderId = authorized();
            handle(Commands.voidPayment(orderId));
            handle(Commands.settle(orderId));
            return forOrder(orderId, "PaymentSettlementRejected");
        });
        producers.put("payment-void-rejected", () -> {
            UUID orderId = authorized();
            handle(Commands.settle(orderId));
            handle(Commands.voidPayment(orderId));
            return forOrder(orderId, "PaymentVoidRejected");
        });
        producers.put("payment-refunded", () -> {
            UUID orderId = authorized();
            handle(Commands.settle(orderId));
            handle(Commands.refund(orderId));
            return forOrder(orderId, "PaymentRefunded");
        });
        producers.put("payment-refund-rejected", () -> {
            UUID orderId = authorized();
            handle(Commands.voidPayment(orderId));
            handle(Commands.refund(orderId));
            return forOrder(orderId, "PaymentRefundRejected");
        });
        producers.put("payment-created-over-http", () -> overHttp("PaymentCreated"));
        producers.put("payment-authorized-over-http", () -> overHttp("PaymentAuthorized"));
        producers.put("payment-settled-over-http", () -> overHttp("PaymentSettled"));
        producers.put("payment-refunded-over-http", () -> overHttp("PaymentRefunded"));
        return producers;
    }

    @TestFactory
    Stream<DynamicTest> publishesEveryEventAsItsExample() {
        return producers().entrySet().stream().map(entry -> dynamicTest(entry.getKey(), () -> {
            Sent sent = entry.getValue().get();
            ProducedMessage message = ProducedMessage.of(jdbc, sent.key(), sent.eventType());
            Map<String, UUID> generated = new LinkedHashMap<>(sent.ids());
            generated.put("eventId", message.eventId());
            message.assertMatches(TOPIC, entry.getKey(), "eventType", generated);
        }));
    }

    @Test
    void everyExampleOfTheTopicIsCovered() {
        assertThat(producers().keySet()).containsExactlyInAnyOrderElementsOf(Contracts.names(TOPIC));
    }

    /** An order's payment: keyed by payment id, and its merchant reference is the order id. */
    private Sent forOrder(UUID orderId, String eventType) {
        UUID paymentId = jdbc.queryForObject("SELECT id FROM payments WHERE merchant_reference = ?", UUID.class,
                orderId.toString());
        return new Sent(paymentId, eventType,
                Map.of("paymentId", paymentId, "orderId", orderId, "merchantReference", orderId));
    }

    /** A payment made, authorized, settled and refunded over the HTTP API, for no order. */
    private Sent overHttp(String eventType) {
        PaymentApi api = new PaymentApi(as(anonymous, "olga", "payments:write", "payments:operate"));
        String paymentId = paymentIdOf(api.create("create-" + UUID.randomUUID(), "INVOICE-1001"));
        api.authorize(paymentId, "authorize-" + UUID.randomUUID());
        api.settle(paymentId, "settle-" + UUID.randomUUID());
        api.refund(paymentId, "refund-" + UUID.randomUUID());
        UUID id = UUID.fromString(paymentId);
        return new Sent(id, eventType, Map.of("paymentId", id));
    }

    private UUID authorized() {
        UUID orderId = UUID.randomUUID();
        handle(Commands.authorize(orderId, "125.5000", "USD"));
        return orderId;
    }

    /** Over the provider's limit. */
    private UUID declined() {
        UUID orderId = UUID.randomUUID();
        handle(Commands.authorize(orderId, "10000.0100", "USD"));
        return orderId;
    }

    /** Applies the command, and then whatever it asked of the payment provider. */
    private void handle(PaymentCommand command) {
        handler.handle(command);
        while (worker.runReady() > 0) {
            // until the provider has answered everything
        }
    }
}
