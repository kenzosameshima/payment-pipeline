package com.example.payments.service.exception;

/** The Idempotency-Key was already used for a different request: the client has a bug, and nothing is executed. */
public class IdempotencyKeyReusedException extends RuntimeException {

    public IdempotencyKeyReusedException(String operation, String key) {
        super("The idempotency key " + key + " was already used for a different " + operation + " request");
    }
}
