package com.example.inventory.support;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** A message as the service left it in the outbox, to be held against its example. */
public final class ProducedMessage {

    private final Map<String, Object> row;
    private final ObjectNode payload;

    private ProducedMessage(Map<String, Object> row) {
        this.row = row;
        this.payload = Contracts.json((String) row.get("payload"));
    }

    /** The only message of this type written under this key; the key is what the relay sends it with. */
    public static ProducedMessage of(JdbcTemplate jdbc, UUID key, String eventType) {
        return new ProducedMessage(jdbc.queryForMap(
                "SELECT event_id, topic, event_type, payload FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
                key, eventType));
    }

    public UUID eventId() {
        return (UUID) row.get("event_id");
    }

    /**
     * Requires the message to be the example, field for field and type for type. Only the values named here, and the
     * time of an event, differ from run to run: each is checked against what it should be, then taken from the example.
     *
     * @param typeField  the payload field that repeats the event_type column
     * @param generated  payload field to the value this run gave it
     */
    public void assertMatches(String topic, String name, String typeField, Map<String, UUID> generated) {
        ObjectNode example = Contracts.json(Contracts.body(topic, name));
        assertThat(row.get("topic")).isEqualTo(topic);
        assertThat(row.get("event_type")).isEqualTo(example.required(typeField).textValue());

        ObjectNode actual = payload.deepCopy();
        generated.forEach((field, value) -> {
            assertThat(actual.get(field)).as(field).isEqualTo(TextNode.valueOf(value.toString()));
            actual.set(field, example.required(field));
        });
        if (example.has("occurredAt")) {
            assertThat(actual.path("occurredAt").isTextual()).as("occurredAt is a string").isTrue();
            Instant.parse(actual.get("occurredAt").textValue());
            actual.set("occurredAt", example.get("occurredAt"));
        }
        assertThat(actual).isEqualTo(example);
    }
}
