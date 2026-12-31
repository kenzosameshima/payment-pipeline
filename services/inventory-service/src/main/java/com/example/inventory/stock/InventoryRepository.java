package com.example.inventory.stock;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQL for stock and reservations. Plain JDBC on purpose: every change is one statement the database applies
 * atomically, and the rows a reservation touches are locked explicitly, in a fixed order.
 */
@Repository
public class InventoryRepository {

    private final JdbcClient jdbc;

    public InventoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Locks the stock rows of these SKUs until the transaction ends and returns them. The rows come back (and
     * are locked) in SKU order, so two orders that touch overlapping SKUs lock them in the same order and
     * cannot deadlock. SKUs with no row are simply absent from the result.
     */
    public List<StockLevel> lockStock(Collection<String> skus) {
        return jdbc.sql("SELECT sku, available, reserved FROM stock WHERE sku IN (:skus) ORDER BY sku FOR UPDATE")
                .param("skus", skus)
                .query(StockLevel.class)
                .list();
    }

    /** Moves stock from available to reserved. The CHECK constraints refuse a negative level. */
    public void hold(String sku, int quantity, OffsetDateTime now) {
        adjust(sku, -quantity, quantity, now);
    }

    /** Moves stock from reserved back to available. */
    public void giveBack(String sku, int quantity, OffsetDateTime now) {
        adjust(sku, quantity, -quantity, now);
    }

    private void adjust(String sku, int availableDelta, int reservedDelta, OffsetDateTime now) {
        jdbc.sql("""
                        UPDATE stock
                        SET available = available + :availableDelta,
                            reserved = reserved + :reservedDelta,
                            updated_at = :now
                        WHERE sku = :sku
                        """)
                .param("availableDelta", availableDelta)
                .param("reservedDelta", reservedDelta)
                .param("now", now)
                .param("sku", sku)
                .update();
    }

    /**
     * Sets the free quantity of a SKU, creating it if needed, and records who did. Reserved stock is untouched.
     *
     * The quantity it had is read under the row's lock, which is held until the change is committed, so changes made at
     * the same time are recorded as the chain they are. A SKU that somebody else is just creating is waited for by the insert,
     * and then found: rows are never deleted.
     */
    @Transactional
    public StockLevel setAvailable(String sku, int available, String changedBy, OffsetDateTime now) {
        boolean created = jdbc.sql("""
                        INSERT INTO stock (sku, available, reserved, updated_at) VALUES (:sku, :available, 0, :now)
                        ON CONFLICT (sku) DO NOTHING
                        """)
                .param("sku", sku)
                .param("available", available)
                .param("now", now)
                .update() == 1;
        if (created) {
            recordChange(sku, null, available, changedBy, now);
            return new StockLevel(sku, available, 0);
        }

        StockLevel before = lockStock(List.of(sku)).getFirst();
        jdbc.sql("UPDATE stock SET available = :available, updated_at = :now WHERE sku = :sku")
                .param("available", available)
                .param("now", now)
                .param("sku", sku)
                .update();
        recordChange(sku, before.available(), available, changedBy, now);
        return new StockLevel(sku, available, before.reserved());
    }

    private void recordChange(String sku, Integer before, int after, String changedBy, OffsetDateTime now) {
        jdbc.sql("""
                        INSERT INTO stock_changes (sku, available_before, available_after, changed_by, changed_at)
                        VALUES (:sku, :before, :after, :changedBy, :now)
                        """)
                .param("sku", sku)
                .param("before", before)
                .param("after", after)
                .param("changedBy", changedBy)
                .param("now", now)
                .update();
    }

    /** Every time somebody set the free quantity of the SKU, oldest first. */
    public List<StockChange> changes(String sku) {
        return jdbc.sql("""
                        SELECT available_before, available_after, changed_by, changed_at
                        FROM stock_changes WHERE sku = :sku ORDER BY id
                        """)
                .param("sku", sku)
                .query(StockChange.class)
                .list();
    }

    public Optional<StockLevel> findStock(String sku) {
        return jdbc.sql("SELECT sku, available, reserved FROM stock WHERE sku = :sku")
                .param("sku", sku)
                .query(StockLevel.class)
                .optional();
    }

    public List<StockLevel> allStock() {
        return jdbc.sql("SELECT sku, available, reserved FROM stock ORDER BY sku")
                .query(StockLevel.class)
                .list();
    }

    public Optional<Reservation> findReservation(UUID orderId) {
        return jdbc.sql("SELECT order_id, status, reason FROM reservations WHERE order_id = :orderId")
                .param("orderId", orderId)
                .query((rs, row) -> new Reservation(
                        rs.getObject("order_id", UUID.class),
                        ReservationStatus.valueOf(rs.getString("status")),
                        rs.getString("reason")))
                .optional();
    }

    public List<Item> reservedItems(UUID orderId) {
        return jdbc.sql("SELECT sku, quantity FROM reservation_items WHERE order_id = :orderId ORDER BY sku")
                .param("orderId", orderId)
                .query(Item.class)
                .list();
    }

    public void insertReservation(UUID orderId, ReservationStatus status, String reason, OffsetDateTime now) {
        jdbc.sql("""
                        INSERT INTO reservations (order_id, status, reason, created_at, updated_at)
                        VALUES (:orderId, :status, :reason, :now, :now)
                        """)
                .param("orderId", orderId)
                .param("status", status.name())
                .param("reason", reason)
                .param("now", now)
                .update();
    }

    public void insertItems(UUID orderId, List<Item> items) {
        for (Item item : items) {
            jdbc.sql("INSERT INTO reservation_items (order_id, sku, quantity) VALUES (:orderId, :sku, :quantity)")
                    .param("orderId", orderId)
                    .param("sku", item.sku())
                    .param("quantity", item.quantity())
                    .update();
        }
    }

    public void updateReservation(UUID orderId, ReservationStatus status, OffsetDateTime now) {
        jdbc.sql("UPDATE reservations SET status = :status, updated_at = :now WHERE order_id = :orderId")
                .param("status", status.name())
                .param("now", now)
                .param("orderId", orderId)
                .update();
    }
}
