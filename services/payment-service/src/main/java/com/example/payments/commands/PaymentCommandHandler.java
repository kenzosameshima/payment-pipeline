package com.example.payments.commands;

import com.example.messaging.consumer.ProcessedMessages;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.events.PaymentEventType;
import com.example.payments.events.PaymentEvents;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.repository.VoidedOrders;
import com.example.payments.service.PaymentLifecycle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * Applies a command from the order service, exactly once, however many times it is delivered.
 *
 * The claim on the command id, the payment change and the event for it commit in one transaction. If anything
 * fails after the claim, it rolls back with the rest, so a retry can still apply the command; if it succeeds, a
 * duplicate finds the claim and does nothing.
 *
 * Commands are also idempotent by state, and the ones a sender retries (settle and void) always answer: a settle
 * for a payment that is already SETTLED, or a void for one that is already VOIDED or DECLINED, changes nothing and
 * acknowledges again. A void for an order that has no payment is acknowledged too, and remembered, so that an
 * authorization arriving after its own cancellation does nothing.
 * A sender retries when it has not heard back, and it may not have heard because the first
 * answer was late or reached it in a state that no longer wanted it; answering again lets it converge instead of
 * waiting for ever. The extra acknowledgement is harmless: a sender ignores an answer it no longer needs.
 * When a command cannot be applied because of the payment's state, the state stays as it is and a rejection event
 * says why. Authorizing is not retried by the sender, so a repeated authorization is simply ignored.
 */
@Service
public class PaymentCommandHandler {

    public enum Outcome {
        AUTHORIZED,
        DECLINED,
        SETTLED,
        VOIDED,
        /** The command could not be applied to the payment's state; a rejection event was published. */
        REJECTED,
        /** The payment is already in the state the command asks for; nothing changed. A settle or void is acknowledged again. */
        ALREADY_DONE,
        /** This exact command was applied before; nothing changed. */
        DUPLICATE,
        /** There is no payment to settle for the order. Commands of one order are applied in order, so this means the sender is wrong. */
        PAYMENT_NOT_FOUND
    }

    private static final Logger log = LoggerFactory.getLogger(PaymentCommandHandler.class);

    private final ProcessedMessages processedMessages;
    private final PaymentRepository payments;
    private final VoidedOrders voidedOrders;
    private final PaymentLifecycle lifecycle;
    private final PaymentEvents events;

    public PaymentCommandHandler(ProcessedMessages processedMessages,
                                 PaymentRepository payments,
                                 VoidedOrders voidedOrders,
                                 PaymentLifecycle lifecycle,
                                 PaymentEvents events) {
        this.processedMessages = processedMessages;
        this.payments = payments;
        this.voidedOrders = voidedOrders;
        this.lifecycle = lifecycle;
        this.events = events;
    }

    @Transactional
    public Outcome handle(PaymentCommand command) {
        if (!processedMessages.claim(command.commandId())) {
            return Outcome.DUPLICATE;
        }
        return switch (command.type()) {
            case AUTHORIZE_PAYMENT -> authorize(command);
            case SETTLE_PAYMENT -> settle(command);
            case VOID_PAYMENT -> voidPayment(command);
        };
    }

    private Outcome authorize(PaymentCommand command) {
        if (payments.findByOrderId(command.orderId()).isPresent()) {
            // A different command id for the same order: the payment was already made.
            return Outcome.ALREADY_DONE;
        }
        if (voidedOrders.contains(command.orderId())) {
            log.warn("Ignored {} {}: order {} was given up before it had a payment", command.type(), command.commandId(), command.orderId());
            return Outcome.ALREADY_DONE;
        }

        Payment payment = lifecycle.createForOrder(command.orderId(), command.amount(), command.currency());
        return lifecycle.authorize(payment).getStatus() == PaymentStatus.DECLINED ? Outcome.DECLINED : Outcome.AUTHORIZED;
    }

    private Outcome settle(PaymentCommand command) {
        Optional<Payment> found = payments.findByOrderId(command.orderId());
        if (found.isEmpty()) {
            return notFound(command);
        }
        Payment payment = found.get();
        return switch (payment.getStatus()) {
            case AUTHORIZED -> {
                lifecycle.settle(payment);
                yield Outcome.SETTLED;
            }
            case SETTLED -> acknowledge(PaymentEventType.PAYMENT_SETTLED, payment, null);
            default -> reject(PaymentEventType.PAYMENT_SETTLEMENT_REJECTED, payment,
                    "The payment is " + payment.getStatus() + "; only AUTHORIZED payments can be settled");
        };
    }

    private Outcome voidPayment(PaymentCommand command) {
        Optional<Payment> found = payments.findByOrderId(command.orderId());
        if (found.isEmpty()) {
            // Whoever asked is waiting to be told it is done, and an authorization that turns up later must do nothing.
            boolean first = voidedOrders.add(command.orderId());
            events.recordVoidWithoutPayment(command.orderId());
            return first ? Outcome.VOIDED : Outcome.ALREADY_DONE;
        }
        Payment payment = found.get();
        return switch (payment.getStatus()) {
            case CREATED, AUTHORIZED -> {
                lifecycle.voidPayment(payment);
                yield Outcome.VOIDED;
            }
            case VOIDED -> acknowledge(PaymentEventType.PAYMENT_VOIDED, payment, null);
            case DECLINED -> acknowledge(PaymentEventType.PAYMENT_VOIDED, payment, "Nothing to void: the payment was declined");
            case SETTLED -> reject(PaymentEventType.PAYMENT_VOID_REJECTED, payment,
                    "The payment is already SETTLED and cannot be voided");
        };
    }

    /** The payment is already as the command wants it: change nothing, but say so again. */
    private Outcome acknowledge(PaymentEventType type, Payment payment, String reason) {
        events.record(type, payment, reason);
        return Outcome.ALREADY_DONE;
    }

    private Outcome reject(PaymentEventType type, Payment payment, String reason) {
        events.record(type, payment, reason);
        return Outcome.REJECTED;
    }

    private Outcome notFound(PaymentCommand command) {
        log.warn("{} {} for order {}: there is no payment for it", command.type(), command.commandId(), command.orderId());
        return Outcome.PAYMENT_NOT_FOUND;
    }
}
