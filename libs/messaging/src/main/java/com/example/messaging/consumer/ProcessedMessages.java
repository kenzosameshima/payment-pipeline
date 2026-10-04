package com.example.messaging.consumer;

import com.example.messaging.MessagingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * The record of messages a service has applied, for exactly-once effects on top of at-least-once delivery.
 *
 * Call {@link #claim} first in the transaction that applies a message. The claim and the effect then commit
 * together: if anything fails after the claim, it rolls back with the effect, so a retry can still apply the
 * message; if it succeeds, a duplicate finds the claim and does nothing.
 */
public class ProcessedMessages {

    private final JdbcClient jdbc;

    public ProcessedMessages(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records that this message is being applied. Returns false if it already was. A concurrent duplicate
     * waits on the unique index until the first transaction finishes: if that commits this returns false, if
     * it rolls back this call claims the message itself.
     *
     * {@link Propagation#MANDATORY}: a claim outside the transaction of its effect would defeat the point.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean claim(UUID messageId) {
        return jdbc.sql("""
                        INSERT INTO processed_events (event_id, processed_at)
                        VALUES (:messageId, :now)
                        ON CONFLICT (event_id) DO NOTHING
                        """)
                .param("messageId", messageId)
                .param("now", MessagingTime.now())
                .update() == 1;
    }

    public int purgeBefore(OffsetDateTime cutoff) {
        return jdbc.sql("DELETE FROM processed_events WHERE processed_at < :cutoff")
                .param("cutoff", cutoff)
                .update();
    }
}
