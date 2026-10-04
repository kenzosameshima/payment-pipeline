package com.example.payments.commands;

import com.example.messaging.consumer.ProcessedMessages;
import com.example.payments.config.PaymentProperties;
import com.example.payments.domain.Payment;
import com.example.payments.events.PaymentEventType;
import com.example.payments.events.PaymentEvents;
import com.example.payments.repository.PaymentRepository;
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
 * acknowledges again. A sender retries when it has not heard back, and it may not have heard because the first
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
        /** No payment exists for the order. Commands of one order are applied in order, so this means the sender is wrong. */
        PAYMENT_NOT_FOUND
    }

    private static final Logger log = LoggerFactory.getLogger(PaymentCommandHandler.class);

    private final ProcessedMessages processedMessages;
    private final PaymentRepository payments;
    private final PaymentLifecycle lifecycle;
    private final PaymentEvents events;
    private final PaymentProperties properties;

    public PaymentCommandHandler(ProcessedMessages processedMessages,
                                 PaymentRepository payments,
                                 PaymentLifecycle lifecycle,
                                 PaymentEvents events,
                                 PaymentProperties properties) {
        this.processedMessages = processedMessages;
        this.payments = payments;
        this.lifecycle = lifecycle;
        this.events = events;
        this.properties = properties;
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
        String reference = reference(command);
        if (payments.findFirstByMerchantReferenceOrderByCreatedAtAsc(reference).isPresent()) {
            // A different command id for the same order: the payment was already made.
            return Outcome.ALREADY_DONE;
        }

        Payment payment = lifecycle.create(reference, command.amount(), command.currency());
        if (command.amount().compareTo(properties.authorizationLimit()) > 0) {
            lifecycle.decline(payment, "The amount exceeds the authorization limit of " + properties.authorizationLimit().toPlainString());
            return Outcome.DECLINED;
        }
        lifecycle.authorize(payment);
        return Outcome.AUTHORIZED;
    }

    private Outcome settle(PaymentCommand command) {
        Optional<Payment> found = payments.findFirstByMerchantReferenceOrderByCreatedAtAsc(reference(command));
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
        Optional<Payment> found = payments.findFirstByMerchantReferenceOrderByCreatedAtAsc(reference(command));
        if (found.isEmpty()) {
            return notFound(command);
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

    private static String reference(PaymentCommand command) {
        return command.orderId().toString();
    }
}
