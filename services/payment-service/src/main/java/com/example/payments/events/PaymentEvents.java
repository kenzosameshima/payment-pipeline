package com.example.payments.events;

import com.example.messaging.outbox.OutboxWriter;
import com.example.payments.domain.Payment;
import com.example.payments.service.Timestamps;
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

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(PaymentEventType type, Payment payment) {
        UUID eventId = UUID.randomUUID();
        PaymentEventPayload payload = new PaymentEventPayload(
                eventId,
                type.wireName(),
                Timestamps.now(),
                payment.getId(),
                payment.getMerchantReference(),
                payment.getAmount().toPlainString(),
                payment.getCurrency(),
                payment.getStatus().name());

        outbox.record(eventId, TOPIC, payment.getId(), type.wireName(), payload);
    }
}
