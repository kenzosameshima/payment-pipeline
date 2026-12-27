package com.example.payments.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** All payments, in pages ordered by id, for whoever compares them with other systems. */
@Repository
public class PaymentExport {

    public record Row(UUID id, UUID orderId, String status, BigDecimal amount, String currency, OffsetDateTime updatedAt) {
    }

    private final JdbcClient jdbc;

    public PaymentExport(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * {@code updatedAt} is when the payment, or anything asked of the provider about it, last changed. The payment's own
     * row changes only once an answer is applied. Until then the provider may already have taken the money, and a reader
     * that saw an old timestamp would take that for a disagreement.
     *
     * @param after the last id of the page before; null for the first page
     */
    public List<Row> after(UUID after, int limit) {
        JdbcClient.StatementSpec query = jdbc.sql("""
                        SELECT p.id, p.order_id, p.status, p.amount, p.currency,
                               GREATEST(p.updated_at, (SELECT max(o.updated_at) FROM provider_operations o WHERE o.payment_id = p.id)) AS updated_at
                        FROM payments p
                        """ + (after == null ? "" : "WHERE p.id > :after ") + "ORDER BY p.id LIMIT :limit")
                .param("limit", limit);
        return (after == null ? query : query.param("after", after)).query(Row.class).list();
    }
}
