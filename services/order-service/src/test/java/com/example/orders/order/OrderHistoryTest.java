package com.example.orders.order;

import com.example.httpsecurity.Caller;
import com.example.orders.api.CreateOrderRequest;
import com.example.orders.api.CreateOrderRequest.ItemRequest;
import com.example.orders.saga.OrderSaga;
import com.example.orders.support.Events;
import com.example.orders.support.PostgresTestConfig;
import com.example.orders.support.Prices;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What an order went through can be told afterwards, by whom and why, and nobody can rewrite it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false"
})
@Import(PostgresTestConfig.class)
class OrderHistoryTest {

    @Autowired
    private OrderService orders;
    @Autowired
    private OrderSaga saga;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TestRestTemplate anonymous;

    @BeforeEach
    void setPrices() {
        Prices.set(jdbc, "WIDGET-1", "USD", "62.75");
    }

    @Test
    void everyStatusIsKeptWithItsCause() {
        UUID id = placed();
        UUID payment = UUID.randomUUID();
        saga.on(Events.paymentAuthorized(id, payment));
        saga.on(Events.stockReserved(id));
        saga.on(Events.paymentSettled(id, payment));
        saga.refund(id, "olga", "sent back");

        assertThat(history(id)).containsExactly(
                "- > AWAITING_PAYMENT: PLACED by alice",
                "AWAITING_PAYMENT > AWAITING_STOCK: PAYMENT_AUTHORIZED by -",
                "AWAITING_STOCK > AWAITING_SETTLEMENT: STOCK_RESERVED by -",
                "AWAITING_SETTLEMENT > CONFIRMED: PAYMENT_SETTLED by -",
                "CONFIRMED > CANCELLING: REFUND by olga");
    }

    @Test
    void theEventThatCausedAChangeCanBeFound() {
        UUID id = placed();
        var event = Events.paymentAuthorized(id, UUID.randomUUID());

        saga.on(event);

        assertThat(jdbc.queryForObject("SELECT cause_id FROM order_status_changes WHERE order_id = ? AND cause = 'PAYMENT_AUTHORIZED'", String.class, id))
                .isEqualTo(event.eventId().toString());
    }

    @Test
    void aTimeoutIsACauseToo() {
        UUID id = placed();
        jdbc.update("UPDATE orders SET deadline_at = now() - interval '5 seconds' WHERE id = ?", id);

        saga.expireOverdue();

        assertThat(history(id)).endsWith("AWAITING_PAYMENT > CANCELLING: TIMEOUT by -");
        assertThat(jdbc.queryForObject("SELECT reason FROM order_status_changes WHERE order_id = ? AND cause = 'TIMEOUT'", String.class, id))
                .isEqualTo("Payment authorization timed out");
    }

    @Test
    void aChangeMadeInTheDatabaseByHandShowsAsOne() {
        UUID id = placed();

        jdbc.update("UPDATE orders SET status = 'CONFIRMED' WHERE id = ?", id);

        assertThat(history(id)).last().asString().startsWith("AWAITING_PAYMENT > CONFIRMED: DATABASE by ").doesNotEndWith("by -");
    }

    @Test
    void whatIsWrittenStays() {
        UUID id = placed();
        jdbc.update("INSERT INTO order_interventions (order_id, action, operator, note, status_before, status_after, created_at) "
                + "VALUES (?, 'RETRY', 'olga', 'n', 'NEEDS_ATTENTION', 'CANCELLING', now())", id);

        for (String table : List.of("order_status_changes", "order_interventions", "prices")) {
            assertThatThrownBy(() -> jdbc.update("DELETE FROM " + table)).as(table).isInstanceOf(DataAccessException.class).hasMessageContaining("only ever added to");
            assertThatThrownBy(() -> jdbc.execute("TRUNCATE " + table)).as(table).isInstanceOf(DataAccessException.class);
        }
        assertThatThrownBy(() -> jdbc.update("UPDATE order_status_changes SET actor = 'somebody else'")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE prices SET unit_price = 1")).isInstanceOf(DataAccessException.class);
    }

    @Test
    void whatWasOrderedStays() {
        UUID id = placed();

        for (String change : List.of("amount = 0.01", "currency = 'JPY'", "idempotency_key = 'another'", "request_fingerprint = 'another'",
                "status = 'CONFIRMED', amount = 0.01")) {
            assertThatThrownBy(() -> jdbc.update("UPDATE orders SET " + change + " WHERE id = ?", id)).as(change)
                    .isInstanceOf(DataAccessException.class).hasMessageContaining("cannot be changed");
        }
        for (String change : List.of("UPDATE order_items SET unit_price = 0.01", "UPDATE order_items SET quantity = 1", "DELETE FROM order_items", "TRUNCATE order_items")) {
            assertThatThrownBy(() -> jdbc.execute(change)).as(change).isInstanceOf(DataAccessException.class).hasMessageContaining("only ever added to");
        }
        assertThat(jdbc.update("UPDATE orders SET amount = amount, attempts = attempts + 1 WHERE id = ?", id)).as("writing the same amount changes nothing").isEqualTo(1);
    }

    @Test
    void operatorsReadIt() {
        UUID id = placed();
        String path = "/api/v1/orders/" + id + "/history";

        ResponseEntity<String> read = as(anonymous, "olga", "orders:operate").getForEntity(path, String.class);

        assertThat(read.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(read.getBody(), "$[*].statusAfter")).containsExactly("AWAITING_PAYMENT");
        assertThat(JsonPath.<String>read(read.getBody(), "$[0].actor")).isEqualTo("alice");
        assertThat(as(anonymous, "alice", "orders:read", "orders:write").getForEntity(path, String.class).getStatusCode().value()).isEqualTo(403);
        assertThat(as(anonymous, "olga", "orders:operate").getForEntity("/api/v1/orders/" + UUID.randomUUID() + "/history", String.class)
                .getStatusCode().value()).isEqualTo(404);
    }

    private UUID placed() {
        CreateOrderRequest request = new CreateOrderRequest(List.of(new ItemRequest("WIDGET-1", 2)), null, "USD");
        return orders.place(new Caller("alice", Set.of()), request, "key-" + UUID.randomUUID()).id();
    }

    private List<String> history(UUID id) {
        return jdbc.queryForList("""
                SELECT coalesce(status_before, '-') || ' > ' || status_after || ': ' || cause || ' by ' || coalesce(actor, '-')
                FROM order_status_changes WHERE order_id = ? ORDER BY id""", String.class, id);
    }
}
