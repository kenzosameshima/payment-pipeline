package com.example.reconciliation;

import com.example.reconciliation.Finding.Code;
import com.example.reconciliation.Snapshot.Balance;
import com.example.reconciliation.Snapshot.LedgerEntry;
import com.example.reconciliation.Snapshot.Order;
import com.example.reconciliation.Snapshot.OrderStatus;
import com.example.reconciliation.Snapshot.Payment;
import com.example.reconciliation.Snapshot.PaymentStatus;
import com.example.reconciliation.Snapshot.ProviderPayment;
import com.example.reconciliation.Snapshot.ProviderStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Compares what the sources said. Pure: a snapshot in, findings out.
 *
 * A contradiction that involves a record changed after {@code restingSince} is in flight, not a disagreement: the others
 * may not have heard yet, or were read before it changed.
 */
final class Comparison {

    private final Snapshot snapshot;
    private final Instant restingSince;
    private final Map<String, Payment> paymentsById = new HashMap<>();
    private final Map<String, Payment> paymentsByOrder = new HashMap<>();

    private final List<Finding> disagreements = new ArrayList<>();
    private final List<Finding> inFlight = new ArrayList<>();
    private final List<Finding> needsAttention = new ArrayList<>();

    private Comparison(Snapshot snapshot, Instant restingSince) {
        this.snapshot = snapshot;
        this.restingSince = restingSince;
        for (Payment payment : snapshot.payments()) {
            paymentsById.put(payment.id(), payment);
            if (payment.orderId() != null) {
                Payment other = paymentsByOrder.put(payment.orderId(), payment);
                if (other != null) {
                    throw new IllegalStateException("Payments " + other.id() + " and " + payment.id() + " are both for order " + payment.orderId());
                }
            }
        }
    }

    static Report compare(Snapshot snapshot, Instant restingSince) {
        Comparison comparison = new Comparison(snapshot, restingSince);
        comparison.compareOrdersWithPayments();
        comparison.comparePaymentsWithTheLedger();
        comparison.compareBalancesWithTheirEntries();
        comparison.comparePaymentsWithTheProvider();
        return new Report(List.copyOf(comparison.disagreements), List.copyOf(comparison.inFlight), List.copyOf(comparison.needsAttention));
    }

    // ---- orders and payments -----------------------------------------------------------------------------------------

    private void compareOrdersWithPayments() {
        Map<String, Order> ordersById = new HashMap<>();
        for (Order order : snapshot.orders()) {
            ordersById.put(order.id(), order);
            Payment payment = paymentsByOrder.get(order.id());
            if (order.status() == OrderStatus.NEEDS_ATTENTION) {
                // Whatever is wrong with it, a person has been asked to look already.
                needsAttention.add(new Finding(Code.ORDER_NEEDS_ATTENTION, order.id(), order.paymentId(),
                        "The saga has given up on the order; " + (payment == null ? "there is no payment for it." : "its payment is " + payment.status() + ".")));
            } else {
                checkOutcome(order, payment);
                checkLink(order, payment);
            }
        }
        for (Payment payment : snapshot.payments()) {
            if (payment.status().wasSettled() && payment.orderId() != null && !ordersById.containsKey(payment.orderId())) {
                report(Code.SETTLED_FOR_UNKNOWN_ORDER, payment.orderId(), payment.id(),
                        "The payment is " + payment.status() + " for an order that the order service does not know.", payment.updatedAt());
            }
        }
    }

    /** Whether the order ended the way its payment did. */
    private void checkOutcome(Order order, Payment payment) {
        boolean settled = payment != null && payment.status() == PaymentStatus.SETTLED;
        switch (order.status()) {
            case CONFIRMED -> {
                if (payment == null) {
                    reportOrder(Code.ORDER_CONFIRMED_NOT_SETTLED, order, null, "The order is CONFIRMED, but there is no payment for it.");
                } else if (!settled) {
                    reportOrder(Code.ORDER_CONFIRMED_NOT_SETTLED, order, payment, "The order is CONFIRMED, but its payment is " + payment.status() + ".");
                } else if (!payment.money().isSameAs(order.money())) {
                    reportOrder(Code.ORDER_AMOUNT_MISMATCH, order, payment,
                            "The order is CONFIRMED for " + order.money() + ", but its payment was for " + payment.money() + ".");
                }
            }
            case CANCELLED, REJECTED -> {
                if (settled) {
                    reportOrder(Code.ORDER_UNDONE_BUT_SETTLED, order, payment, "The order is " + order.status() + ", but its payment is SETTLED.");
                } else if (payment != null && payment.status() == PaymentStatus.AUTHORIZED) {
                    reportOrder(Code.ORDER_UNDONE_BUT_HELD, order, payment, "The order is " + order.status() + ", but its payment is still AUTHORIZED.");
                }
            }
            default -> {
                // Refunded counts too: the order should have ended CANCELLED.
                if (payment != null && payment.status().wasSettled()) {
                    reportOrder(Code.ORDER_UNFINISHED_BUT_SETTLED, order, payment,
                            "The payment is " + payment.status() + ", but its order is still " + order.status() + ".");
                }
            }
        }
    }

    /**
     * Whether the order names the payment that was made for it. An order that was undone may never have heard of its
     * payment, and one that is still waiting may not have yet, so only a confirmed order has to name one.
     */
    private void checkLink(Order order, Payment payment) {
        if (order.paymentId() == null) {
            if (order.status() == OrderStatus.CONFIRMED && payment != null) {
                reportOrder(Code.ORDER_PAYMENT_MISMATCH, order, payment, "The order is CONFIRMED and names no payment, but this one was made for it.");
            }
            return;
        }
        if (payment != null && payment.id().equals(order.paymentId()) || payment == null && order.status() == OrderStatus.CONFIRMED) {
            return; // the same payment, or none at all, which was reported as such
        }
        Payment named = paymentsById.get(order.paymentId());
        report(Code.ORDER_PAYMENT_MISMATCH, order.id(), order.paymentId(),
                "The order names this payment, but " + (payment == null ? "no payment was made for it." : "the one made for it is " + payment.id() + "."),
                order.updatedAt(), changed(payment), changed(named));
    }

    // ---- payments and the ledger -------------------------------------------------------------------------------------

    private void comparePaymentsWithTheLedger() {
        Map<String, LedgerEntry> entriesByPayment = new HashMap<>();
        for (LedgerEntry entry : snapshot.entries()) {
            entriesByPayment.put(entry.paymentId(), entry);
            Payment payment = paymentsById.get(entry.paymentId());
            if (payment == null || !payment.status().wasSettled()) {
                report(Code.LEDGER_ENTRY_NOT_SETTLED, payment == null ? null : payment.orderId(), entry.paymentId(),
                        "The ledger has an entry of " + entry.money() + ", but "
                                + (payment == null ? "the payment service does not know the payment." : "the payment is " + payment.status() + "."),
                        entry.recordedAt(), changed(payment));
            }
        }
        for (Payment payment : snapshot.payments()) {
            if (!payment.status().wasSettled()) {
                continue;
            }
            LedgerEntry entry = entriesByPayment.get(payment.id());
            if (entry == null) {
                reportPayment(Code.SETTLED_NOT_IN_LEDGER, payment, "The payment is " + payment.status() + ", but the ledger has no entry for it.");
            } else {
                if (!entry.money().isSameAs(payment.money())) {
                    reportEntry(Code.LEDGER_AMOUNT_MISMATCH, payment, entry,
                            "The payment was settled for " + payment.money() + ", but the ledger has " + entry.money() + ".");
                }
                checkRefund(payment, entry);
            }
        }
    }

    /** Only whole payments are refunded, so the ledger has given back all of it or nothing. */
    private void checkRefund(Payment payment, LedgerEntry entry) {
        if (payment.status() == PaymentStatus.SETTLED) {
            if (entry.refunded().signum() != 0) {
                reportEntry(Code.LEDGER_REFUND_NOT_REFUNDED, payment, entry,
                        "The payment is SETTLED, but the ledger has " + entry.refunded() + " " + entry.money().currency() + " refunded.");
            }
        } else if (entry.refunded().signum() == 0) {
            reportEntry(Code.REFUND_NOT_IN_LEDGER, payment, entry, "The payment is REFUNDED, but the ledger has nothing refunded.");
        } else if (entry.refunded().compareTo(payment.money().amount()) != 0) {
            reportEntry(Code.LEDGER_REFUND_MISMATCH, payment, entry, "The payment of " + payment.money()
                    + " is REFUNDED, but the ledger has " + entry.refunded() + " " + entry.money().currency() + " refunded.");
        }
    }

    /** The ledger read both sides at one moment, so a difference is never a matter of timing. */
    private void compareBalancesWithTheirEntries() {
        for (Balance balance : snapshot.balances()) {
            if (balance.total().compareTo(balance.entriesTotal()) != 0 || balance.entries() != balance.entriesCount()) {
                report(Code.LEDGER_BALANCE_MISMATCH, null, null,
                        "The " + balance.currency() + " balance is " + balance.total() + " from " + balance.entries()
                                + " entries, but the ledger has " + balance.entriesCount() + " entries that add up to " + balance.entriesTotal() + ".");
            }
        }
    }

    // ---- payments and the provider -----------------------------------------------------------------------------------

    /**
     * What the provider holds has no timestamp. The payment's covers it, because it also says when the provider was last
     * asked, and because the provider is read before the payments (see {@link Sources}).
     */
    private void comparePaymentsWithTheProvider() {
        Map<String, ProviderPayment> heldByPayment = new HashMap<>();
        for (ProviderPayment held : snapshot.providerPayments()) {
            heldByPayment.put(held.paymentId(), held);
            Payment payment = paymentsById.get(held.paymentId());
            // A payment is recorded here before the provider is asked, so an unknown one is not a matter of timing.
            if (payment == null && held.status() != ProviderStatus.NONE) {
                report(Code.UNKNOWN_PAYMENT_AT_PROVIDER, null, held.paymentId(),
                        "The provider has the payment as " + held.status() + ", but the payment service does not know it.");
            }
            if (held.captures() > 1) {
                report(Code.CAPTURED_MORE_THAN_ONCE, payment == null ? null : payment.orderId(), held.paymentId(),
                        "The provider captured the payment " + held.captures() + " times.", changed(payment));
            }
            if (held.refunds() > 1) {
                report(Code.REFUNDED_MORE_THAN_ONCE, payment == null ? null : payment.orderId(), held.paymentId(),
                        "The provider refunded the payment " + held.refunds() + " times.", changed(payment));
            }
        }
        for (Payment payment : snapshot.payments()) {
            checkMoneyAtProvider(payment, heldByPayment.get(payment.id()));
        }
    }

    private void checkMoneyAtProvider(Payment payment, ProviderPayment held) {
        ProviderStatus there = held == null ? ProviderStatus.NONE : held.status();
        String butThere = held == null ? ", but the provider does not know it." : ", but the provider has it as " + there + ".";
        String here = "The payment is " + payment.status();

        // Refunds come first: money that was, or should have been, given back is not merely captured or not.
        if (payment.status() == PaymentStatus.REFUNDED && there != ProviderStatus.REFUNDED) {
            reportPayment(Code.NOT_REFUNDED_AT_PROVIDER, payment, here + butThere);
        } else if (payment.status() == PaymentStatus.REFUNDED && held.refunds() == 0) {
            reportPayment(Code.NOT_REFUNDED_AT_PROVIDER, payment, here + ", but the provider never refunded it.");
        } else if (payment.status() != PaymentStatus.REFUNDED && there == ProviderStatus.REFUNDED) {
            reportPayment(Code.REFUNDED_ONLY_AT_PROVIDER, payment, here + butThere);
        } else if (payment.status() == PaymentStatus.SETTLED && there != ProviderStatus.CAPTURED) {
            reportPayment(Code.SETTLED_NOT_CAPTURED, payment, here + butThere);
        } else if (payment.status() != PaymentStatus.SETTLED && there == ProviderStatus.CAPTURED) {
            reportPayment(Code.CAPTURED_NOT_SETTLED, payment, here + butThere);
        } else if (payment.status() == PaymentStatus.AUTHORIZED && there != ProviderStatus.AUTHORIZED) {
            reportPayment(Code.NOT_HELD_AT_PROVIDER, payment, here + butThere);
        } else if (payment.status() != PaymentStatus.AUTHORIZED && there == ProviderStatus.AUTHORIZED) {
            reportPayment(Code.STILL_HELD_AT_PROVIDER, payment, here + butThere);
        } else if (payment.status().wasSettled() && held.captures() == 0) {
            reportPayment(Code.SETTLED_NOT_CAPTURED, payment, here + ", but the provider never captured it.");
        }
        if (held != null && held.money() != null && !held.money().isSameAs(payment.money())) {
            reportPayment(Code.PROVIDER_AMOUNT_MISMATCH, payment, "The payment is for " + payment.money() + ", but the provider has it as " + held.money() + ".");
        }
    }

    // ---- reporting ---------------------------------------------------------------------------------------------------

    private void reportOrder(Code code, Order order, Payment payment, String sentence) {
        report(code, order.id(), payment == null ? order.paymentId() : payment.id(), sentence, order.updatedAt(), changed(payment));
    }

    private void reportEntry(Code code, Payment payment, LedgerEntry entry, String sentence) {
        report(code, payment.orderId(), payment.id(), sentence, payment.updatedAt(), entry.recordedAt());
    }

    private void reportPayment(Code code, Payment payment, String sentence) {
        report(code, payment.orderId(), payment.id(), sentence, payment.updatedAt());
    }

    /** @param changes when each record involved last changed; null for one that is not there or has no timestamp */
    private void report(Code code, String orderId, String paymentId, String sentence, Instant... changes) {
        boolean moving = false;
        for (Instant change : changes) {
            moving |= change != null && change.isAfter(restingSince);
        }
        (moving ? inFlight : disagreements).add(new Finding(code, orderId, paymentId, sentence));
    }

    private static Instant changed(Payment payment) {
        return payment == null ? null : payment.updatedAt();
    }
}
