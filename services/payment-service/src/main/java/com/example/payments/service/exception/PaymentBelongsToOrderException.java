package com.example.payments.service.exception;

import java.util.UUID;

public class PaymentBelongsToOrderException extends RuntimeException {

    public PaymentBelongsToOrderException(UUID paymentId) {
        super("Payment " + paymentId + " was made for an order, which authorizes, settles and refunds it");
    }
}
