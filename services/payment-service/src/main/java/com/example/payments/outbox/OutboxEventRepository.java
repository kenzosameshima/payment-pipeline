package com.example.payments.outbox;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {

    /** Oldest first: the relay forwards events in the order they were written. */
    @Query("select e from OutboxEvent e where e.publishedAt is null order by e.id")
    List<OutboxEvent> findUnpublished(Pageable page);

    long countByPublishedAtIsNull();

    /** Creation time of the oldest event still waiting for the relay, or null if nothing is waiting. */
    @Query("select min(e.createdAt) from OutboxEvent e where e.publishedAt is null")
    OffsetDateTime findOldestUnpublishedCreatedAt();

    @Modifying
    @Query("delete from OutboxEvent e where e.publishedAt is not null and e.publishedAt < :cutoff")
    int deletePublishedBefore(@Param("cutoff") OffsetDateTime cutoff);

    /**
     * Transaction-scoped advisory lock. Returns true if this transaction now holds it, false if
     * another transaction does. It is released automatically at commit or rollback, so a crashed
     * relay can never leave it held.
     */
    @Query(value = "SELECT pg_try_advisory_xact_lock(:key)", nativeQuery = true)
    boolean tryAdvisoryLock(@Param("key") long key);
}
