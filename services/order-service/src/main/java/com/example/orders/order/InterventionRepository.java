package com.example.orders.order;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/** SQL for the record of what operators did. There is deliberately no way to change or delete a row here. */
@Repository
public class InterventionRepository {

    private final JdbcClient jdbc;

    public InterventionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void add(UUID orderId, Intervention intervention) {
        jdbc.sql("""
                        INSERT INTO order_interventions (order_id, action, operator, note, status_before, status_after, created_at)
                        VALUES (:orderId, :action, :operator, :note, :statusBefore, :statusAfter, :createdAt)
                        """)
                .param("orderId", orderId)
                .param("action", intervention.action().name())
                .param("operator", intervention.operator())
                .param("note", intervention.note())
                .param("statusBefore", intervention.statusBefore().name())
                .param("statusAfter", intervention.statusAfter().name())
                .param("createdAt", intervention.createdAt())
                .update();
    }

    /** Oldest first. */
    public List<Intervention> findByOrder(UUID orderId) {
        return jdbc.sql("""
                        SELECT action, operator, note, status_before, status_after, created_at
                        FROM order_interventions WHERE order_id = :orderId ORDER BY id
                        """)
                .param("orderId", orderId)
                .query(Intervention.class)
                .list();
    }
}
