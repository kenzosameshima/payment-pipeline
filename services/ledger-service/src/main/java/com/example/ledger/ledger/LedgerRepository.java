package com.example.ledger.ledger;

import com.example.ledger.event.PaymentEvent;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Plain SQL on purpose. Every write here is a single atomic statement (an insert that tolerates a
 * conflict, or an increment), so concurrent consumers never read-modify-write and never need an
 * application-level lock.
 */
@Repository
public class LedgerRepository {

    private final JdbcClient jdbc;

    public LedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records that this event is being applied. Returns false if it already was. A concurrent
     * duplicate waits on the unique index until the first transaction finishes: if that commits this
     * returns false, if it rolls back this call claims the event itself.
     */
    boolean claimEvent(UUID eventId, OffsetDateTime now) {
        return jdbc.sql("""
                        INSERT INTO processed_events (event_id, processed_at)
                        VALUES (:eventId, :now)
                        ON CONFLICT (event_id) DO NOTHING
                        """)
                .param("eventId", eventId)
                .param("now", now)
                .update() == 1;
    }

    /** Returns false if this payment already has an entry (settled once, whatever the event id). */
    boolean insertEntry(PaymentEvent event, OffsetDateTime now) {
        return jdbc.sql("""
                        INSERT INTO ledger_entries
                            (payment_id, event_id, merchant_reference, amount, currency, settled_at, recorded_at)
                        VALUES (:paymentId, :eventId, :merchantReference, :amount, :currency, :settledAt, :now)
                        ON CONFLICT (payment_id) DO NOTHING
                        """)
                .param("paymentId", event.paymentId())
                .param("eventId", event.eventId())
                .param("merchantReference", event.merchantReference())
                .param("amount", event.amount())
                .param("currency", event.currency())
                .param("settledAt", event.occurredAt())
                .param("now", now)
                .update() == 1;
    }

    void addToBalance(String currency, BigDecimal amount) {
        jdbc.sql("""
                        INSERT INTO balances (currency, total, entries)
                        VALUES (:currency, :amount, 1)
                        ON CONFLICT (currency) DO UPDATE
                            SET total = balances.total + EXCLUDED.total,
                                entries = balances.entries + 1
                        """)
                .param("currency", currency)
                .param("amount", amount)
                .update();
    }

    public List<Balance> balances() {
        return jdbc.sql("SELECT currency, total, entries FROM balances ORDER BY currency")
                .query(Balance.class)
                .list();
    }

    public int purgeProcessedBefore(OffsetDateTime cutoff) {
        return jdbc.sql("DELETE FROM processed_events WHERE processed_at < :cutoff")
                .param("cutoff", cutoff)
                .update();
    }
}
