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
 * Commands are also idempotent by state: a settle for a payment that is already SETTLED, or a void for one that
 * is already VOIDED, changes nothing and publishes nothing. The event for the first application is already on
 * its way (the outbox is reliable), so the sender hears the outcome without a second event. When a command cannot
 * be applied because of the payment's state, the state stays as it is and a rejection event says why: the
 * sender must hear about every outcome, or its saga would wait for ever.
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
        /** The payment is already in the state the command asks for; nothing changed. */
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
            case SETTLED -> Outcome.ALREADY_DONE;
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
            case VOIDED, DECLINED -> Outcome.ALREADY_DONE;
            case SETTLED -> reject(PaymentEventType.PAYMENT_VOID_REJECTED, payment,
                    "The payment is already SETTLED and cannot be voided");
        };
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
