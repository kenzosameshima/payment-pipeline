package com.example.orders.order;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * SQL for orders. Plain JDBC on purpose: every change is one statement, and the rows a saga step touches are
 * locked explicitly with {@code FOR UPDATE}, so an event and a timeout for the same order never run at once.
 */
@Repository
public class OrderRepository {

    private static final String COLUMNS = """
            id, owner, idempotency_key, request_fingerprint, amount, currency, status, failure_reason, payment_id,
            deadline_at, attempts, void_payment_pending, release_stock_pending, refund_payment_pending, payment_taken,
            payment_undo_failed, created_at, updated_at""";

    private final JdbcClient jdbc;

    public OrderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the order unless its owner has used the idempotency key. Returns false if so. A concurrent request with
     * the same owner and key waits on the unique index until the first transaction finishes: if that commits this returns
     * false and the caller replays the existing order, if it rolls back this call inserts the order itself.
     */
    public boolean insert(Order order) {
        return jdbc.sql("""
                        INSERT INTO orders (id, owner, idempotency_key, request_fingerprint, amount, currency, status, failure_reason,
                                            payment_id, deadline_at, attempts, void_payment_pending, release_stock_pending,
                                            refund_payment_pending, payment_taken, payment_undo_failed, created_at, updated_at)
                        VALUES (:id, :owner, :key, :fingerprint, :amount, :currency, :status, :failureReason,
                                :paymentId, :deadlineAt, :attempts, :voidPending, :releasePending,
                                :refundPending, :paymentTaken, :undoFailed, :createdAt, :updatedAt)
                        ON CONFLICT (owner, idempotency_key) DO NOTHING
                        """)
                .param("id", order.id())
                .param("owner", order.owner())
                .param("key", order.idempotencyKey())
                .param("fingerprint", order.fingerprint())
                .param("amount", order.amount())
                .param("currency", order.currency())
                .param("status", order.status().name())
                .param("failureReason", order.failureReason())
                .param("paymentId", order.paymentId())
                .param("deadlineAt", order.deadlineAt())
                .param("attempts", order.attempts())
                .param("voidPending", order.voidPaymentPending())
                .param("releasePending", order.releaseStockPending())
                .param("refundPending", order.refundPaymentPending())
                .param("paymentTaken", order.paymentTaken())
                .param("undoFailed", order.paymentUndoFailed())
                .param("createdAt", order.createdAt())
                .param("updatedAt", order.updatedAt())
                .update() == 1;
    }

    public void insertItems(UUID orderId, List<PricedItem> items) {
        for (PricedItem item : items) {
            jdbc.sql("INSERT INTO order_items (order_id, sku, quantity, unit_price) VALUES (:orderId, :sku, :quantity, :unitPrice)")
                    .param("orderId", orderId)
                    .param("sku", item.sku())
                    .param("quantity", item.quantity())
                    .param("unitPrice", item.unitPrice())
                    .update();
        }
    }

    public List<PricedItem> pricedItems(UUID orderId) {
        return itemsOf(List.of(orderId)).getOrDefault(orderId, List.of());
    }

    /** What the inventory has to know: it is not told what anything costs. */
    public List<OrderItem> items(UUID orderId) {
        return jdbc.sql("SELECT sku, quantity FROM order_items WHERE order_id = :orderId ORDER BY sku")
                .param("orderId", orderId)
                .query(OrderItem.class)
                .list();
    }

    /** The items of several orders in one query, for listings. An order with no items is absent from the map. */
    public Map<UUID, List<PricedItem>> itemsOf(Collection<UUID> orderIds) {
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("SELECT order_id, sku, quantity, unit_price FROM order_items WHERE order_id IN (:orderIds) ORDER BY sku")
                .param("orderIds", orderIds)
                .query(ItemRow.class)
                .list().stream()
                .collect(Collectors.groupingBy(ItemRow::orderId,
                        Collectors.mapping(row -> new PricedItem(row.sku(), row.quantity(), row.unitPrice()), Collectors.toList())));
    }

    private record ItemRow(UUID orderId, String sku, int quantity, BigDecimal unitPrice) {
    }

    public Optional<Order> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE id = :id")
                .param("id", id)
                .query(OrderRepository::map)
                .optional();
    }

    /** Whether the key was used by an order that has no owner, because it was placed before orders had one. */
    public boolean existsWithoutOwner(String key) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM orders WHERE owner IS NULL AND idempotency_key = :key)")
                .param("key", key)
                .query(Boolean.class)
                .single();
    }

    public Optional<Order> findByIdempotencyKey(String owner, String key) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE owner = :owner AND idempotency_key = :key")
                .param("owner", owner)
                .param("key", key)
                .query(OrderRepository::map)
                .optional();
    }

    /** Reads the order and locks its row until the transaction ends: every change to an order goes through here. */
    public Optional<Order> lockById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query(OrderRepository::map)
                .optional();
    }

    public void update(Order order) {
        jdbc.sql("""
                        UPDATE orders
                        SET status = :status, failure_reason = :failureReason, payment_id = :paymentId,
                            deadline_at = :deadlineAt, attempts = :attempts,
                            void_payment_pending = :voidPending, release_stock_pending = :releasePending,
                            refund_payment_pending = :refundPending, payment_taken = :paymentTaken,
                            payment_undo_failed = :undoFailed,
                            updated_at = :updatedAt
                        WHERE id = :id
                        """)
                .param("status", order.status().name())
                .param("failureReason", order.failureReason())
                .param("paymentId", order.paymentId())
                .param("deadlineAt", order.deadlineAt())
                .param("attempts", order.attempts())
                .param("voidPending", order.voidPaymentPending())
                .param("releasePending", order.releaseStockPending())
                .param("refundPending", order.refundPaymentPending())
                .param("paymentTaken", order.paymentTaken())
                .param("undoFailed", order.paymentUndoFailed())
                .param("updatedAt", order.updatedAt())
                .param("id", order.id())
                .update();
    }

    /**
     * Locks and returns orders whose deadline has passed, most overdue first. {@code SKIP LOCKED} leaves out
     * orders another transaction is handling right now (an event arriving, or another instance's scan), so
     * several instances can share the work and an order is never handled twice at once.
     */
    public List<Order> lockOverdue(OffsetDateTime now, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + """
                         FROM orders
                        WHERE deadline_at IS NOT NULL AND deadline_at <= :now
                          AND status IN ('AWAITING_PAYMENT', 'AWAITING_STOCK', 'AWAITING_SETTLEMENT', 'CANCELLING')
                        ORDER BY deadline_at
                        LIMIT :limit
                        FOR UPDATE SKIP LOCKED
                        """)
                .param("now", now)
                .param("limit", limit)
                .query(OrderRepository::map)
                .list();
    }

    public long countByStatus(OrderStatus status) {
        return jdbc.sql("SELECT count(*) FROM orders WHERE status = :status")
                .param("status", status.name())
                .query(Long.class)
                .single();
    }

    public List<Order> findByStatus(OrderStatus status, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE status = :status ORDER BY created_at DESC LIMIT :limit")
                .param("status", status.name())
                .param("limit", limit)
                .query(OrderRepository::map)
                .list();
    }

    /** Orders by id, strictly after the given one, or from the first if it is null. The primary key serves it, however far in the page is. */
    public List<Order> findAfter(UUID after, int limit) {
        JdbcClient.StatementSpec page = after == null
                ? jdbc.sql("SELECT " + COLUMNS + " FROM orders ORDER BY id LIMIT :limit")
                : jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE id > :after ORDER BY id LIMIT :limit").param("after", after);
        return page.param("limit", limit).query(OrderRepository::map).list();
    }

    private static Order map(ResultSet rs, int row) throws SQLException {
        return new Order(
                rs.getObject("id", UUID.class),
                rs.getString("owner"),
                rs.getString("idempotency_key"),
                rs.getString("request_fingerprint"),
                rs.getObject("amount", BigDecimal.class),
                rs.getString("currency"),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getString("failure_reason"),
                rs.getObject("payment_id", UUID.class),
                rs.getObject("deadline_at", OffsetDateTime.class),
                rs.getInt("attempts"),
                rs.getBoolean("void_payment_pending"),
                rs.getBoolean("release_stock_pending"),
                rs.getBoolean("refund_payment_pending"),
                rs.getBoolean("payment_taken"),
                rs.getBoolean("payment_undo_failed"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
