package com.example.orders.order;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Reads every status an order has had. The database writes them itself; see {@link ChangeCause}. */
@Repository
public class OrderStatusChanges {

    /**
     * @param statusBefore null for the change that created it
     * @param cause        what changed it; DATABASE if somebody did by hand
     * @param causeId      the message that did, if one did
     * @param actor        who asked for it, if a person did
     */
    public record Change(OrderStatus statusBefore, OrderStatus statusAfter, String cause, String causeId, String actor, String reason,
                         OffsetDateTime changedAt) {
    }

    private final JdbcClient jdbc;

    public OrderStatusChanges(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Oldest first. */
    public List<Change> of(UUID orderId) {
        return jdbc.sql("""
                        SELECT status_before, status_after, cause, cause_id, actor, reason, changed_at
                        FROM order_status_changes WHERE order_id = :id ORDER BY id
                        """)
                .param("id", orderId)
                .query(Change.class)
                .list();
    }
}
