package com.example.ledger.ledger;

import com.example.ledger.event.PaymentEvent;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Plain SQL on purpose. Every write here only adds (an insert, of which the first tolerates a
 * conflict, or an atomic increment), so concurrent consumers never read-modify-write and never need an
 * application-level lock.
 */
@Repository
public class LedgerRepository {

    private final JdbcClient jdbc;

    public LedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Writes a settlement: the provider owes us the money (a debit, positive), and it was earned (a credit, negative).
     * Returns false if this payment already has one (settled once, whatever the event id).
     */
    boolean insertSettlement(PaymentEvent event, OffsetDateTime now) {
        Optional<Long> entry = jdbc.sql("""
                        INSERT INTO journal_entries
                            (payment_id, kind, event_id, merchant_reference, currency, occurred_at, recorded_at)
                        VALUES (:paymentId, 'SETTLEMENT', :eventId, :merchantReference, :currency, :occurredAt, :now)
                        ON CONFLICT (payment_id, kind) DO NOTHING
                        RETURNING id
                        """)
                .param("paymentId", event.paymentId())
                .param("eventId", event.eventId())
                .param("merchantReference", event.merchantReference())
                .param("currency", event.currency())
                .param("occurredAt", event.occurredAt())
                .param("now", now)
                .query(Long.class)
                .optional();
        if (entry.isEmpty()) {
            return false;
        }
        jdbc.sql("""
                        INSERT INTO journal_postings (entry_id, account, amount, currency)
                        VALUES (:entry, 'PROVIDER_RECEIVABLE', :amount, :currency),
                               (:entry, 'SALES', -:amount, :currency)
                        """)
                .param("entry", entry.get())
                .param("amount", event.amount())
                .param("currency", event.currency())
                .update();
        return true;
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

    /** What every account holds, from the postings themselves. An account nothing was posted to is not listed. */
    public List<AccountBalance> accountBalances() {
        return jdbc.sql("""
                        SELECT currency, account, sum(amount) AS balance
                        FROM journal_postings GROUP BY currency, account ORDER BY currency, account
                        """)
                .query(AccountBalance.class)
                .list();
    }

    /** The settled payments after this payment id (null for the first ones), ordered by it. */
    public List<LedgerEntry> entriesAfter(UUID after, int limit) {
        JdbcClient.StatementSpec query = jdbc.sql("""
                        SELECT e.payment_id, p.amount, e.currency, e.recorded_at
                        FROM journal_entries e
                        JOIN journal_postings p ON p.entry_id = e.id AND p.account = 'PROVIDER_RECEIVABLE'
                        WHERE e.kind = 'SETTLEMENT' %s
                        ORDER BY e.payment_id LIMIT :limit
                        """.formatted(after == null ? "" : "AND e.payment_id > :after"))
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
                        FULL JOIN (SELECT j.currency, sum(p.amount) AS total, count(*) AS entries
                                   FROM journal_entries j
                                   LEFT JOIN journal_postings p ON p.entry_id = j.id AND p.account = 'PROVIDER_RECEIVABLE'
                                   GROUP BY j.currency) e USING (currency)
                        ORDER BY currency
                        """)
                .query(BalanceCheck.class)
                .list();
    }
}
