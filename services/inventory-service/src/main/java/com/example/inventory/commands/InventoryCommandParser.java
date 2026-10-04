package com.example.inventory.commands;

import com.example.inventory.stock.Item;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Turns a Kafka message body into an {@link InventoryCommand}, rejecting anything the service cannot act on.
 *
 * An unknown command type is an error, not something to skip: a sender asking for something this service does
 * not do has a bug, and dropping the request silently would leave its saga waiting. Unknown fields are still
 * ignored, so the sender can add fields without breaking this consumer.
 *
 * A reservation lists each SKU once, sorted. A request that repeats a SKU is read as the sum of its lines, so
 * the handler can lock the rows in a fixed order and never reserve one SKU twice.
 */
@Component
public class InventoryCommandParser {

    static final int MAX_ITEMS = 100;
    static final int MAX_QUANTITY = 1_000_000;
    static final int MAX_SKU_LENGTH = 64;

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RawItem(String sku, Integer quantity) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Raw(UUID commandId, String commandType, UUID orderId, List<RawItem> items) {
    }

    private final ObjectMapper objectMapper;

    public InventoryCommandParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public InventoryCommand parse(String body) {
        if (body == null || body.isBlank()) {
            throw new MalformedCommandException("The message body is empty", null);
        }

        Raw raw;
        try {
            raw = objectMapper.readValue(body, Raw.class);
        } catch (JsonProcessingException ex) {
            throw new MalformedCommandException("The message is not a valid inventory command: " + ex.getOriginalMessage(), ex);
        }
        if (raw == null) {
            throw new MalformedCommandException("The message is not a valid inventory command: null", null);
        }

        require(raw.commandId() != null, "commandId", raw);
        require(raw.orderId() != null, "orderId", raw);
        CommandType type = CommandType.fromWireName(raw.commandType()).orElseThrow(() ->
                new MalformedCommandException("Unknown command type '" + raw.commandType() + "' (command " + raw.commandId() + ")", null));

        List<Item> items = type == CommandType.RESERVE_STOCK ? items(raw) : List.of();
        return new InventoryCommand(raw.commandId(), type, raw.orderId(), items);
    }

    private List<Item> items(Raw raw) {
        require(raw.items() != null && !raw.items().isEmpty(), "items (at least one)", raw);
        require(raw.items().size() <= MAX_ITEMS, "items (at most " + MAX_ITEMS + ")", raw);

        Map<String, Integer> quantityBySku = new TreeMap<>();
        for (RawItem item : raw.items()) {
            require(item != null && item.sku() != null && !item.sku().isBlank() && item.sku().length() <= MAX_SKU_LENGTH,
                    "an item sku (1 to " + MAX_SKU_LENGTH + " characters)", raw);
            require(item.quantity() != null && item.quantity() > 0 && item.quantity() <= MAX_QUANTITY,
                    "the quantity of " + item.sku() + " (1 to " + MAX_QUANTITY + ")", raw);
            quantityBySku.merge(item.sku(), item.quantity(), Integer::sum);
        }
        require(quantityBySku.values().stream().allMatch(quantity -> quantity <= MAX_QUANTITY), "a total quantity (at most " + MAX_QUANTITY + ")", raw);
        return quantityBySku.entrySet().stream().map(entry -> new Item(entry.getKey(), entry.getValue())).toList();
    }

    private static void require(boolean valid, String field, Raw raw) {
        if (!valid) {
            throw new MalformedCommandException("Missing or invalid " + field + " (command " + raw.commandId() + ")", null);
        }
    }
}
