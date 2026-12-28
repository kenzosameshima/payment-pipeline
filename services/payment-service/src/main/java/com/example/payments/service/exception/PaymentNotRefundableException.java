package com.example.payments.service.exception;

/** There is nothing to refund, or it is being refunded already; the payment is unchanged. */
public class PaymentNotRefundableException extends RuntimeException {

    public PaymentNotRefundableException(String message) {
        super(message);
    }
}
