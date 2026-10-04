package com.example.inventory.events;

import com.example.inventory.stock.Item;
import com.example.messaging.MessagingTime;
import com.example.messaging.outbox.OutboxWriter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Records inventory events in the outbox, in the transaction that changes the stock.
 *
 * The event is a row committed together with the stock change, so it exists if and only if the change
 * committed; the relay then publishes it to {@link #TOPIC}, keyed by order id so the events of one order stay
 * in order. {@link Propagation#MANDATORY} fails fast if there is no transaction to join.
 */
@Service
public class InventoryEvents {

    public static final String TOPIC = "inventory.events";

    private final OutboxWriter outbox;

    public InventoryEvents(OutboxWriter outbox) {
        this.outbox = outbox;
    }

    /** @param reason why, for a failed reservation; null otherwise */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(InventoryEventType type, UUID orderId, List<Item> items, String reason) {
        UUID eventId = UUID.randomUUID();
        InventoryEventPayload payload = new InventoryEventPayload(eventId, type.wireName(), MessagingTime.now(), orderId, items, reason);
        outbox.record(eventId, TOPIC, orderId, type.wireName(), payload);
    }
}
