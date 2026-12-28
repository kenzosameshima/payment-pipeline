package com.example.messaging.outbox;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * SQL for the outbox table (see messaging/schema.sql). Plain JDBC on purpose: it takes part in whatever
 * transaction the caller has open, whether the service uses JPA or not, and every statement is a single
 * atomic operation.
 */
public class OutboxRepository {

    private final JdbcClient jdbc;

    public OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param traceparent the trace the event is written in. If it is null, the event continues the trace of the last one with
     *                    its key: what a scheduled job decides about an order belongs to that order's trace.
     */
    public void insert(UUID eventId, UUID key, String topic, String eventType, String payload, String traceparent, OffsetDateTime createdAt) {
        jdbc.sql("""
                        INSERT INTO outbox_events (event_id, aggregate_id, topic, event_type, payload, traceparent, created_at)
                        VALUES (:eventId, :key, :topic, :eventType, :payload,
                                COALESCE(CAST(:traceparent AS VARCHAR),
                                         (SELECT traceparent FROM outbox_events WHERE aggregate_id = :key ORDER BY id DESC LIMIT 1)),
                                :createdAt)
                        """)
                .param("eventId", eventId)
                .param("key", key)
                .param("topic", topic)
                .param("eventType", eventType)
                .param("payload", payload)
                .param("traceparent", traceparent)
                .param("createdAt", createdAt)
                .update();
    }

    /** Oldest first: the relay forwards events in the order they were written. */
    public List<OutboxRecord> findUnpublished(int limit) {
        return jdbc.sql("""
                        SELECT id, event_id, aggregate_id, topic, event_type, payload, traceparent, created_at
                        FROM outbox_events
                        WHERE published_at IS NULL
                        ORDER BY id
                        LIMIT :limit
                        """)
                .param("limit", limit)
                .query((rs, row) -> new OutboxRecord(
                        rs.getLong("id"),
                        rs.getObject("event_id", UUID.class),
                        rs.getObject("aggregate_id", UUID.class),
                        rs.getString("topic"),
                        rs.getString("event_type"),
                        rs.getString("payload"),
                        rs.getString("traceparent"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }

    /** @param ids at least one */
    public void markPublished(List<Long> ids, OffsetDateTime publishedAt) {
        jdbc.sql("UPDATE outbox_events SET published_at = :publishedAt WHERE id IN (:ids)")
                .param("publishedAt", publishedAt)
                .param("ids", ids)
                .update();
    }

    public long countPending() {
        return jdbc.sql("SELECT count(*) FROM outbox_events WHERE published_at IS NULL")
                .query(Long.class)
                .single();
    }

    /** Creation time of the oldest event still waiting for the relay, or null if nothing is waiting. */
    public OffsetDateTime oldestPendingCreatedAt() {
        List<OffsetDateTime> result = jdbc.sql("SELECT min(created_at) FROM outbox_events WHERE published_at IS NULL")
                .query((rs, row) -> rs.getObject(1, OffsetDateTime.class))
                .list();
        return result.isEmpty() ? null : result.get(0);
    }

    public int deletePublishedBefore(OffsetDateTime cutoff) {
        return jdbc.sql("DELETE FROM outbox_events WHERE published_at IS NOT NULL AND published_at < :cutoff")
                .param("cutoff", cutoff)
                .update();
    }

    /**
     * Transaction-scoped advisory lock. Returns true if this transaction now holds it, false if another
     * transaction does. It is released automatically at commit or rollback, so a crashed relay can never
     * leave it held.
     */
    public boolean tryAdvisoryLock(long key) {
        return jdbc.sql("SELECT pg_try_advisory_xact_lock(:key)")
                .param("key", key)
                .query(Boolean.class)
                .single();
    }
}
