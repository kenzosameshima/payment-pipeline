package com.example.payments.events;

import com.example.messaging.MessagingTime;
import com.example.messaging.outbox.OutboxWriter;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Records payment events in the outbox, in the transaction that changes the payment.
 *
 * The event is a row committed together with the state change, so it exists if and only if the change
 * committed; the relay then publishes it to {@link #TOPIC}, keyed by payment id so the events of one
 * payment stay in order. {@link Propagation#MANDATORY} fails fast if there is no transaction to join.
 */
@Service
public class PaymentEvents {

    public static final String TOPIC = "payment.events";

    private final OutboxWriter outbox;

    public PaymentEvents(OutboxWriter outbox) {
        this.outbox = outbox;
    }

    // Each entry point carries the annotation: the call below is on this object, so it does not pass
    // through the transactional proxy, and the check must happen before anything else does.
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(PaymentEventType type, Payment payment) {
        record(type, payment, null);
    }

    /** @param reason why, for events that need one (a decline or a rejection); null otherwise */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(PaymentEventType type, Payment payment, String reason) {
        UUID eventId = UUID.randomUUID();
        PaymentEventPayload payload = new PaymentEventPayload(
                eventId,
                type.wireName(),
                MessagingTime.now(),
                payment.getId(),
                payment.getOrderId(),
                payment.getMerchantReference(),
                payment.getAmount().toPlainString(),
                payment.getCurrency(),
                payment.getStatus().name(),
                reason);

        outbox.record(eventId, TOPIC, payment.getId(), type.wireName(), payload);
    }

    /** Says that an order's payment is void when there never was one, so there is no payment to describe or to key by. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordVoidWithoutPayment(UUID orderId) {
        UUID eventId = UUID.randomUUID();
        PaymentEventPayload payload = new PaymentEventPayload(eventId, PaymentEventType.PAYMENT_VOIDED.wireName(), MessagingTime.now(),
                null, orderId, null, null, null, PaymentStatus.VOIDED.name(), "Nothing to void: there is no payment for the order");
        outbox.record(eventId, TOPIC, orderId, PaymentEventType.PAYMENT_VOIDED.wireName(), payload);
    }
}
