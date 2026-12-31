package com.example.payments.service.exception;

/** The Idempotency-Key cannot be stored, or is not text that can be shown and logged as it is. The message does not repeat it. */
public class InvalidIdempotencyKeyException extends RuntimeException {

    public InvalidIdempotencyKeyException(int maxLength) {
        super("Idempotency-Key must be at most " + maxLength + " printable ASCII characters");
    }
}
