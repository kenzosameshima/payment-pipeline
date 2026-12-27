package com.example.ledger.ledger;

import com.example.ledger.event.PaymentEvent;
import com.example.messaging.MessagingTime;
import com.example.messaging.consumer.ProcessedMessages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;

/**
 * Applies payment events to the ledger exactly once, however many times they are delivered.
 *
 * Kafka delivers at least once, and so does the payment service's outbox, so duplicates are normal.
 * The effect (an entry and a balance increment) and the record that the event was applied commit in
 * one transaction. If anything fails after the event is claimed, the claim rolls back with it, so a
 * retry can still apply the event; if it succeeds, a duplicate finds the claim and does nothing.
 */
@Service
public class LedgerService {

    public enum Outcome {
        /** The event was applied. */
        APPLIED,
        /** This exact event was applied before; nothing changed. */
        DUPLICATE,
        /** A different event already settled this payment; nothing changed. */
        ALREADY_SETTLED,
        /** A different event already refunded this payment; nothing changed. */
        ALREADY_REFUNDED,
        /** Not an event the ledger acts on. */
        IGNORED
    }

    private static final Logger log = LoggerFactory.getLogger(LedgerService.class);

    private final LedgerRepository repository;
    private final ProcessedMessages processedMessages;

    public LedgerService(LedgerRepository repository, ProcessedMessages processedMessages) {
        this.repository = repository;
        this.processedMessages = processedMessages;
    }

    @Transactional
    public Outcome handle(PaymentEvent event) {
        if (!event.isSettlement() && !event.isRefund()) {
            return Outcome.IGNORED;
        }

        OffsetDateTime now = MessagingTime.now();
        if (!processedMessages.claim(event.eventId())) {
            return Outcome.DUPLICATE;
        }
        return event.isSettlement() ? settle(event, now) : refund(event, now);
    }

    private Outcome settle(PaymentEvent event, OffsetDateTime now) {
        if (!repository.insertSettlement(event, now)) {
            // Defence in depth: the event id was new, but the payment is already settled. Counting it
            // again would overstate the balance, so the event is recorded as seen and otherwise dropped.
            log.warn("Payment {} is already settled; ignoring event {}", event.paymentId(), event.eventId());
            return Outcome.ALREADY_SETTLED;
        }
        repository.addToBalance(event.currency(), event.amount());
        return Outcome.APPLIED;
    }

    /**
     * A payment's settlement comes before its refund, unless the settlement was dead-lettered. The refund happened all the
     * same, so it is recorded; the totals are right again once the settlement is published again.
     */
    private Outcome refund(PaymentEvent event, OffsetDateTime now) {
        if (!repository.insertRefund(event, now)) {
            log.warn("Payment {} is already refunded; ignoring event {}", event.paymentId(), event.eventId());
            return Outcome.ALREADY_REFUNDED;
        }
        repository.addToBalance(event.currency(), event.amount().negate());
        return Outcome.APPLIED;
    }
}
