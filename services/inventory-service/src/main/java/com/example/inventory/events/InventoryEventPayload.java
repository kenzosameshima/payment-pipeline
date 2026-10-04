package com.example.inventory.events;

import com.example.inventory.stock.Item;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * The JSON body of every inventory event (schema version 1). The reason is present only on a failed
 * reservation.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record InventoryEventPayload(
        UUID eventId,
        String eventType,
        OffsetDateTime occurredAt,
        UUID orderId,
        List<Item> items,
        String reason) {
}
