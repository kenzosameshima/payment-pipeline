package com.example.provider;

/** What goes wrong with one request to the provider. */
public enum Fault {
    /** Answers 503 without doing anything. */
    UNAVAILABLE,
    /** Does what was asked, then drops the connection: the caller cannot tell whether it happened. */
    LOSE_RESPONSE
}
