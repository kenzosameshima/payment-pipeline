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

    /** The entries after this payment id (null for the first ones), ordered by it. */
    public List<LedgerEntry> entriesAfter(UUID after, int limit) {
        JdbcClient.StatementSpec query = jdbc.sql("SELECT payment_id, amount, currency, recorded_at FROM ledger_entries "
                        + (after == null ? "" : "WHERE payment_id > :after ")
                        + "ORDER BY payment_id LIMIT :limit")
                .param("limit", limit);
        return (after == null ? query : query.param("after", after)).query(LedgerEntry.class).list();
    }

    /**
     * One statement on purpose: it reads the balances and the entries in one snapshot, so a settlement that commits
     * meanwhile is in both or in neither. Read one after the other, they would differ whenever the ledger is busy.
     */
    public List<BalanceCheck> checkBalances() {
        return jdbc.sql("""
                        SELECT currency, COALESCE(b.total, 0) AS total, COALESCE(b.entries, 0) AS entries,
                               COALESCE(e.total, 0) AS entries_total, COALESCE(e.entries, 0) AS entries_count
                        FROM balances b
                        FULL JOIN (SELECT currency, sum(amount) AS total, count(*) AS entries
                                   FROM ledger_entries GROUP BY currency) e USING (currency)
                        ORDER BY currency
                        """)
                .query(BalanceCheck.class)
                .list();
    }
}
