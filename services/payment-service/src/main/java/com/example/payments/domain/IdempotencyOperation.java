package com.example.payments.domain;

public enum IdempotencyOperation {
    AUTHORIZE_PAYMENT,
    SETTLE_PAYMENT,
    REFUND_PAYMENT
}
