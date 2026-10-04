package com.example.inventory.commands;

import com.example.messaging.consumer.MalformedMessageException;

/**
 * The command can never be applied, however often it is retried (not JSON, a required field is missing, an
 * unknown command type). It goes straight to the dead-letter topic instead of being retried.
 */
public class MalformedCommandException extends MalformedMessageException {

    public MalformedCommandException(String message, Throwable cause) {
        super(message, cause);
    }
}
