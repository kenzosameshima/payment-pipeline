package com.example.payments.repository;

import com.example.payments.domain.IdempotencyOperation;
import com.example.payments.domain.IdempotencyRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Optional;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, Long> {

    Optional<IdempotencyRecord> findByCallerAndOperationAndIdempotencyKey(String caller, IdempotencyOperation operation, String idempotencyKey);

    /** Whether the key was recorded before keys belonged to a caller. */
    boolean existsByOperationAndIdempotencyKeyAndCallerIsNull(IdempotencyOperation operation, String idempotencyKey);

    /**
     * Atomically claims an idempotency key of this caller's for the request with this fingerprint. Returns 1 if this call
     * inserted the PROCESSING marker, 0 if the key already exists.
     *
     * A plain INSERT that violates the unique constraint cannot be caught and recovered from inside
     * the same transaction: the failed Hibernate session is left unusable. ON CONFLICT DO NOTHING
     * makes a duplicate an ordinary result. Under concurrency, PostgreSQL makes the second inserter
     * wait for the first transaction to finish; if it commits, this returns 0 and the caller replays
     * the stored result, and if it rolls back, this call claims the key itself.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO idempotency_records (caller, operation, idempotency_key, request_fingerprint, status, created_at, updated_at)
            VALUES (:caller, :#{#operation.name()}, :idempotencyKey, :fingerprint, 'PROCESSING', :now, :now)
            ON CONFLICT (caller, operation, idempotency_key) DO NOTHING
            """, nativeQuery = true)
    int claimKey(@Param("caller") String caller,
                 @Param("operation") IdempotencyOperation operation,
                 @Param("idempotencyKey") String idempotencyKey,
                 @Param("fingerprint") String fingerprint,
                 @Param("now") OffsetDateTime now);
}
