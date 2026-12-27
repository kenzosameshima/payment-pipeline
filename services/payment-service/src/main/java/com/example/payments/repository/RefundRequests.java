package com.example.payments.repository;

import com.example.messaging.MessagingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.UUID;

/** Who asked for each refund, and why. Rows are only ever added. */
@Repository
public class RefundRequests {

    private final JdbcClient jdbc;

    public RefundRequests(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param requestedBy the subject of the caller's token, or the id of the command
     * @param reason      why; null for a command, which carries none
     */
    public void add(UUID paymentId, String requestedBy, String reason) {
        jdbc.sql("""
                        INSERT INTO payment_refund_requests (payment_id, requested_by, reason, requested_at)
                        VALUES (:paymentId, :requestedBy, :reason, :now)
                        """)
                .param("paymentId", paymentId)
                .param("requestedBy", requestedBy)
                .param("reason", reason)
                .param("now", MessagingTime.now())
                .update();
    }
}
