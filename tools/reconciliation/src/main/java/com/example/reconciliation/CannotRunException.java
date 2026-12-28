package com.example.reconciliation;

/** The comparison could not be made, so nothing can be said about whether the sources agree. The message is for the user. */
final class CannotRunException extends RuntimeException {

    CannotRunException(String message) {
        super(message);
    }
}
