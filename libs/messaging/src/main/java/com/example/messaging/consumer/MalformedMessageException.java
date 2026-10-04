package com.example.messaging.consumer;

/**
 * The message can never be processed, however often it is retried (not JSON, a required field is missing,
 * a value is not a number). The consumer sends it straight to the dead-letter topic instead of retrying.
 * Services extend or throw it from their parsers.
 */
public class MalformedMessageException extends RuntimeException {

    public MalformedMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
