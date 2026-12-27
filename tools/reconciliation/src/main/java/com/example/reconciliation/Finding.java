package com.example.reconciliation;

/**
 * One thing the comparison found.
 *
 * @param orderId   the order involved; null if there is none
 * @param paymentId the payment involved; null if there is none
 */
record Finding(Code code, String orderId, String paymentId, String sentence) {

    /** Stable: scripts and alerts may depend on them. What to do about each is in the README. */
    enum Code {
        ORDER_CONFIRMED_NOT_SETTLED,
        ORDER_AMOUNT_MISMATCH,
        ORDER_PAYMENT_MISMATCH,
        ORDER_UNDONE_BUT_SETTLED,
        ORDER_UNDONE_BUT_HELD,
        ORDER_UNFINISHED_BUT_SETTLED,
        SETTLED_FOR_UNKNOWN_ORDER,

        SETTLED_NOT_IN_LEDGER,
        LEDGER_AMOUNT_MISMATCH,
        LEDGER_ENTRY_NOT_SETTLED,
        REFUND_NOT_IN_LEDGER,
        LEDGER_REFUND_MISMATCH,
        LEDGER_REFUND_NOT_REFUNDED,
        LEDGER_BALANCE_MISMATCH,

        SETTLED_NOT_CAPTURED,
        CAPTURED_NOT_SETTLED,
        CAPTURED_MORE_THAN_ONCE,
        NOT_REFUNDED_AT_PROVIDER,
        REFUNDED_ONLY_AT_PROVIDER,
        REFUNDED_MORE_THAN_ONCE,
        STILL_HELD_AT_PROVIDER,
        NOT_HELD_AT_PROVIDER,
        PROVIDER_AMOUNT_MISMATCH,
        UNKNOWN_PAYMENT_AT_PROVIDER,

        /** Not a disagreement: the saga has already asked for a person. */
        ORDER_NEEDS_ATTENTION
    }
}
