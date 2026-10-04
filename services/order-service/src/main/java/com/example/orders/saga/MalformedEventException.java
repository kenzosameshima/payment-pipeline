package com.example.orders.saga;

import com.example.messaging.consumer.MalformedMessageException;

/**
 * The message can never be processed, however often it is retried (not JSON, no event id). It goes straight to
 * the dead-letter topic instead of being retried.
 */
public class MalformedEventException extends MalformedMessageException {

    public MalformedEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
