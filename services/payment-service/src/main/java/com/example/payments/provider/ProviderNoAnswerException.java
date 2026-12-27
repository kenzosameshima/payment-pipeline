package com.example.payments.provider;

/** The provider gave no decision, so whether it did what was asked is unknown. */
public class ProviderNoAnswerException extends RuntimeException {

    public ProviderNoAnswerException(String message, Throwable cause) {
        super(message, cause);
    }
}
