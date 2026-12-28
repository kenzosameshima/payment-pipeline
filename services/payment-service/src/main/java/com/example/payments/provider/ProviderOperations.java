package com.example.payments.provider;

import com.example.messaging.MessagingTime;
import com.example.observability.Traces;
import com.example.payments.provider.ProviderOperation.Kind;
import com.example.payments.provider.ProviderOperation.Status;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ProviderOperations {

    private static final String COLUMNS = "o.id, o.payment_id, o.kind, o.status, o.attempts, o.reason, o.traceparent";

    /** Due, and not behind another unanswered operation of the same payment. */
    private static final String READY = """
            o.status = 'PENDING' AND o.next_attempt_at <= :now
            AND NOT EXISTS (SELECT 1 FROM provider_operations earlier
                            WHERE earlier.payment_id = o.payment_id AND earlier.status = 'PENDING' AND earlier.seq < o.seq)
            """;

    private final JdbcClient jdbc;
    private final Traces traces;

    public ProviderOperations(JdbcClient jdbc, Traces traces) {
        this.jdbc = jdbc;
        this.traces = traces;
    }

    /** Who asked for it is what {@link com.example.payments.repository.ChangeCause} was told in this transaction. */
    public void add(UUID paymentId, Kind kind) {
        jdbc.sql("""
                        INSERT INTO provider_operations (id, payment_id, kind, status, next_attempt_at, traceparent, requested_by, created_at, updated_at)
                        VALUES (:id, :paymentId, :kind, 'PENDING', :now, :traceparent, NULLIF(current_setting('audit.actor', TRUE), ''), :now, :now)
                        """)
                .param("id", UUID.randomUUID())
                .param("paymentId", paymentId)
                .param("kind", kind.name())
                .param("traceparent", traces.current())
                .param("now", MessagingTime.now())
                .update();
    }

    public Optional<ProviderOperation> find(UUID paymentId, Kind kind) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM provider_operations o WHERE o.payment_id = :paymentId AND o.kind = :kind")
                .param("paymentId", paymentId)
                .param("kind", kind.name())
                .query(ProviderOperation.class)
                .optional();
    }

    /**
     * Takes operations that are ready to be sent and hides them from other workers for the length of the lease. The
     * attempt is counted now, before the call: a process that dies during the call leaves a trace of having made it.
     */
    public List<ProviderOperation> claimReady(int limit, Duration lease) {
        OffsetDateTime now = MessagingTime.now();
        return jdbc.sql("UPDATE provider_operations SET attempts = attempts + 1, next_attempt_at = :leaseEnd, updated_at = :now "
                        + "WHERE id IN (SELECT o.id FROM provider_operations o WHERE " + READY
                        + "ORDER BY o.next_attempt_at LIMIT :limit FOR UPDATE SKIP LOCKED) "
                        + "RETURNING id, payment_id, kind, status, attempts, reason, traceparent")
                .param("now", now)
                .param("leaseEnd", now.plus(lease))
                .param("limit", limit)
                .query(ProviderOperation.class)
                .list();
    }

    /** Like {@link #claimReady}, for one operation; empty if it is not ready or another worker has it. */
    public Optional<ProviderOperation> claim(UUID id, Duration lease) {
        OffsetDateTime now = MessagingTime.now();
        return jdbc.sql("UPDATE provider_operations SET attempts = attempts + 1, next_attempt_at = :leaseEnd, updated_at = :now "
                        + "WHERE id = (SELECT o.id FROM provider_operations o WHERE o.id = :id AND " + READY
                        + "FOR UPDATE SKIP LOCKED) "
                        + "RETURNING id, payment_id, kind, status, attempts, reason, traceparent")
                .param("now", now)
                .param("leaseEnd", now.plus(lease))
                .param("id", id)
                .query(ProviderOperation.class)
                .optional();
    }

    /** Records the answer. Returns false if the operation already had one. */
    public boolean complete(UUID id, Status status, String providerReference, String reason) {
        return jdbc.sql("""
                        UPDATE provider_operations SET status = :status, provider_reference = :reference, reason = :reason, updated_at = :now
                        WHERE id = :id AND status = 'PENDING'
                        """)
                .param("status", status.name())
                .param("reference", providerReference)
                .param("reason", reason)
                .param("now", MessagingTime.now())
                .param("id", id)
                .update() == 1;
    }

    /** Sets when to ask again, unless the lease ran out and somebody else is asking already. */
    public void retryAfter(ProviderOperation operation, Duration delay) {
        jdbc.sql("""
                        UPDATE provider_operations SET next_attempt_at = :next, updated_at = :now
                        WHERE id = :id AND status = 'PENDING' AND attempts = :attempts
                        """)
                .param("next", MessagingTime.now().plus(delay))
                .param("now", MessagingTime.now())
                .param("id", operation.id())
                .param("attempts", operation.attempts())
                .update();
    }

    /** Drops an operation nobody has sent yet. Returns false if it was, or may have been, sent. */
    public boolean cancelUnsent(UUID id) {
        return jdbc.sql("""
                        UPDATE provider_operations SET status = 'CANCELLED', updated_at = :now
                        WHERE id = :id AND status = 'PENDING' AND attempts = 0
                        """)
                .param("now", MessagingTime.now())
                .param("id", id)
                .update() == 1;
    }

    /** Seconds since the oldest unanswered operation was asked for; 0 if there is none. */
    public double oldestPendingAgeSeconds() {
        return jdbc.sql("SELECT COALESCE(EXTRACT(EPOCH FROM (:now - min(created_at))), 0) FROM provider_operations WHERE status = 'PENDING'")
                .param("now", MessagingTime.now())
                .query(Double.class)
                .single();
    }
}
