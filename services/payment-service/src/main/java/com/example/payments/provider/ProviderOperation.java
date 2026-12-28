package com.example.payments.provider;

import java.util.UUID;

/**
 * One thing asked of the payment provider for one payment.
 *
 * @param id       also the idempotency key of every attempt
 * @param attempts how many times it was, or may have been, sent
 * @param reason   why the provider refused it; null otherwise
 * @param traceparent the trace it was asked for in; null if there was none
 */
public record ProviderOperation(UUID id, UUID paymentId, Kind kind, Status status, int attempts, String reason,
                                String traceparent) {

    public enum Kind {
        AUTHORIZE,
        CAPTURE,
        VOID,
        REFUND
    }

    public enum Status {
        /** Not answered yet. It may have been carried out. */
        PENDING,
        APPROVED,
        REFUSED,
        /** Never sent, because it was no longer needed. */
        CANCELLED
    }

    public boolean isPending() {
        return status == Status.PENDING;
    }
}
