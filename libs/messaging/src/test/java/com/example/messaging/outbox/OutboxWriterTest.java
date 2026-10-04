package com.example.messaging.outbox;

import com.example.messaging.support.PostgresTestConfig;
import com.example.messaging.testapp.MessagingTestApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The relay is switched off so rows stay unpublished and can be inspected. */
@SpringBootTest(classes = MessagingTestApplication.class,
        properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class OutboxWriterTest {

    record Sample(UUID eventId, String name, int quantity) {
    }

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE outbox_events");
    }

    @Test
    void writesTheMessageInTheCallersTransaction() {
        UUID eventId = UUID.randomUUID();
        UUID key = UUID.randomUUID();

        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                writer.record(eventId, "orders.events", key, "OrderPlaced", new Sample(eventId, "widget", 3)));

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM outbox_events");
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(row.get("event_id")).isEqualTo(eventId);
        assertThat(row.get("aggregate_id")).isEqualTo(key);
        assertThat(row.get("topic")).isEqualTo("orders.events");
        assertThat(row.get("event_type")).isEqualTo("OrderPlaced");
        assertThat(row.get("payload")).isEqualTo("{\"eventId\":\"" + eventId + "\",\"name\":\"widget\",\"quantity\":3}");
        assertThat(row.get("published_at")).as("not forwarded yet").isNull();
    }

    @Test
    void aRolledBackTransactionLeavesNoMessage() {
        UUID eventId = UUID.randomUUID();

        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            writer.record(eventId, "orders.events", UUID.randomUUID(), "OrderPlaced", new Sample(eventId, "widget", 1));
            throw new IllegalStateException("the business change failed");
        })).hasMessageContaining("business change failed");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Long.class))
                .as("no state change, so no message")
                .isZero();
    }

    @Test
    void refusesToWriteOutsideATransaction() {
        UUID eventId = UUID.randomUUID();

        assertThatThrownBy(() -> writer.record(eventId, "orders.events", UUID.randomUUID(), "OrderPlaced", new Sample(eventId, "w", 1)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void rejectsTheSameEventIdTwice() {
        UUID eventId = UUID.randomUUID();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status ->
                writer.record(eventId, "orders.events", UUID.randomUUID(), "OrderPlaced", new Sample(eventId, "w", 1)));

        assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                writer.record(eventId, "orders.events", UUID.randomUUID(), "OrderPlaced", new Sample(eventId, "w", 1))))
                .isInstanceOf(DuplicateKeyException.class);
    }
}
