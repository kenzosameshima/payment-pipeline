package com.example.reconciliation;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * What the services and the provider said. They were not asked at one instant, so records can disagree only because one
 * changed in between; {@link Comparison} tells those apart by their timestamps.
 */
record Snapshot(List<Order> orders, List<Payment> payments, List<LedgerEntry> entries, List<Balance> balances,
                List<ProviderPayment> providerPayments) {

    enum OrderStatus {
        AWAITING_PAYMENT, AWAITING_STOCK, AWAITING_SETTLEMENT, CANCELLING, CONFIRMED, CANCELLED, REJECTED, NEEDS_ATTENTION
    }

    enum PaymentStatus {
        CREATED, AUTHORIZED, SETTLED, REFUNDED, DECLINED, VOIDED;

        /** Whether the money was ever taken. A REFUNDED payment was SETTLED first. */
        boolean wasSettled() {
            return this == SETTLED || this == REFUNDED;
        }
    }

    enum ProviderStatus {
        /** The provider has heard of the payment and never held anything for it, because it refused. */
        NONE,
        AUTHORIZED, CAPTURED, REFUNDED, VOIDED
    }

    record Money(BigDecimal amount, String currency) {

        /** By value: 10.5 and 10.5000 are the same money. */
        boolean isSameAs(Money other) {
            return amount.compareTo(other.amount) == 0 && currency.equals(other.currency);
        }

        @Override
        public String toString() {
            return amount + " " + currency;
        }
    }

    /** @param paymentId the payment that was authorized for it; null if the order never heard of one */
    record Order(String id, OrderStatus status, String paymentId, Money money, Instant updatedAt) {
    }

    /** @param orderId null for a payment that was made over HTTP */
    record Payment(String id, String orderId, PaymentStatus status, Money money, Instant updatedAt) {
    }

    /**
     * @param money    what was settled
     * @param refunded what was given back of it, in the same currency
     * @param recordedAt when the entry last changed
     */
    record LedgerEntry(String paymentId, Money money, BigDecimal refunded, Instant recordedAt) {
    }

    /** A balance and what its entries add up to, read by the ledger at one moment. */
    record Balance(String currency, BigDecimal total, long entries, BigDecimal entriesTotal, long entriesCount) {
    }

    /** @param money null if the provider never held anything */
    record ProviderPayment(String paymentId, ProviderStatus status, Money money, long captures, long refunds) {
    }
}
