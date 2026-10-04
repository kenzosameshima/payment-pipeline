package com.example.inventory.support;

import com.example.inventory.commands.CommandType;
import com.example.inventory.commands.InventoryCommand;
import com.example.inventory.stock.Item;

import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;

/** Builds commands in the shape the order service sends them. */
public final class Commands {

    private static final Random RANDOM = new Random();

    private Commands() {
    }

    public static InventoryCommand reserve(UUID orderId, Item... items) {
        return new InventoryCommand(UUID.randomUUID(), CommandType.RESERVE_STOCK, orderId, List.of(items));
    }

    public static InventoryCommand release(UUID orderId) {
        return new InventoryCommand(UUID.randomUUID(), CommandType.RELEASE_STOCK, orderId, List.of());
    }

    public static Item item(String sku, int quantity) {
        return new Item(sku, quantity);
    }

    /** A SKU no other test uses, so tests that share a database never touch the same stock row. */
    public static String sku(String name) {
        return name + "-" + Integer.toHexString(RANDOM.nextInt()) + Integer.toHexString(RANDOM.nextInt());
    }

    /** The JSON body the order service puts on the topic for this command. */
    public static String json(InventoryCommand command) {
        String items = command.items().isEmpty() ? "" : ",\"items\":["
                + command.items().stream()
                .map(item -> "{\"sku\":\"" + item.sku() + "\",\"quantity\":" + item.quantity() + "}")
                .collect(Collectors.joining(",")) + "]";
        return "{\"commandId\":\"" + command.commandId() + "\",\"commandType\":\"" + command.type().wireName()
                + "\",\"orderId\":\"" + command.orderId() + "\"" + items + "}";
    }
}
