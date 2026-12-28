package com.example.payments.repository;

import com.example.payments.domain.PaymentStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Reads every status a payment has had. The database writes them itself; see {@link ChangeCause}. */
@Repository
public class PaymentStatusChanges {

    /**
     * @param statusBefore null for the change that created it
     * @param cause        what changed it; DATABASE if somebody did by hand
     * @param causeId      the message or provider operation that did, if one did
     * @param actor        who asked for it, if a person did
     */
    public record Change(PaymentStatus statusBefore, PaymentStatus statusAfter, String cause, String causeId, String actor, String reason,
                         OffsetDateTime changedAt) {
    }

    private final JdbcClient jdbc;

    public PaymentStatusChanges(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Oldest first. */
    public List<Change> of(UUID paymentId) {
        return jdbc.sql("""
                        SELECT status_before, status_after, cause, cause_id, actor, reason, changed_at
                        FROM payment_status_changes WHERE payment_id = :id ORDER BY id
                        """)
                .param("id", paymentId)
                .query(Change.class)
                .list();
    }
}
