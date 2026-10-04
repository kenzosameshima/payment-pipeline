package com.example.orders.order;

/** The Idempotency-Key was used before for a different request. Replaying one request is fine; this is a client bug. */
public class IdempotencyKeyReusedException extends RuntimeException {

    public IdempotencyKeyReusedException(String key) {
        super("The idempotency key '" + key + "' was already used for a different order request");
    }
}
