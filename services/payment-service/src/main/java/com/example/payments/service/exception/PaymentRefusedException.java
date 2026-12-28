package com.example.payments.service.exception;

/** The payment provider refused what was asked; the payment is unchanged. */
public class PaymentRefusedException extends RuntimeException {

    public PaymentRefusedException(String reason) {
        super(reason);
    }
}
