package com.example.ledger.event;

import com.example.messaging.consumer.MalformedMessageException;

/**
 * The message can never be processed, however often it is retried (not JSON, a required field is
 * missing, the amount is not a number). The consumer sends it straight to the dead-letter topic
 * instead of retrying.
 */
public class MalformedEventException extends MalformedMessageException {

    public MalformedEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
