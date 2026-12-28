package com.example.payments.repository;

import com.example.messaging.MessagingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.UUID;

/** The orders whose payment was voided before there was one; no payment may be made for them any more. */
@Repository
public class VoidedOrders {

    private final JdbcClient jdbc;

    public VoidedOrders(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns false if the order was already recorded. */
    public boolean add(UUID orderId) {
        return jdbc.sql("INSERT INTO voided_orders (order_id, voided_at) VALUES (:orderId, :now) ON CONFLICT (order_id) DO NOTHING")
                .param("orderId", orderId)
                .param("now", MessagingTime.now())
                .update() == 1;
    }

    public boolean contains(UUID orderId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM voided_orders WHERE order_id = :orderId)")
                .param("orderId", orderId)
                .query(Boolean.class)
                .single();
    }
}
