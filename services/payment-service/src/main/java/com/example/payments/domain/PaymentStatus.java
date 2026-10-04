package com.example.payments.domain;

public enum PaymentStatus {
    CREATED,
    AUTHORIZED,
    SETTLED,
    /** Refused at authorization (terminal). */
    DECLINED,
    /** Cancelled before settlement, from CREATED or AUTHORIZED (terminal). */
    VOIDED
}
