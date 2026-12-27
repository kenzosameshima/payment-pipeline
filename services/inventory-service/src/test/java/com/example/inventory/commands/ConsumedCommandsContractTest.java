package com.example.inventory.commands;

import com.example.inventory.stock.Item;
import com.example.inventory.support.Contracts;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The parser reads every command in contracts/, which the order service is tested to send. */
class ConsumedCommandsContractTest {

    private static final String TOPIC = "inventory.commands";
    private static final UUID ORDER = UUID.fromString("11111111-1111-4111-8111-111111111111");

    private static final Map<String, InventoryCommand> EXPECTED = Map.of(
            "reserve-stock", new InventoryCommand(id(4), CommandType.RESERVE_STOCK, ORDER,
                    List.of(new Item("GADGET-9", 1), new Item("WIDGET-1", 2))),
            "release-stock", new InventoryCommand(id(5), CommandType.RELEASE_STOCK, ORDER, List.of()));

    private final InventoryCommandParser parser = new InventoryCommandParser(new ObjectMapper());

    @Test
    void readsEveryExample() {
        assertThat(Contracts.names(TOPIC)).containsExactlyInAnyOrderElementsOf(EXPECTED.keySet());
        EXPECTED.forEach((name, expected) ->
                assertThat(parser.parse(Contracts.body(TOPIC, name))).as(name).isEqualTo(expected));
    }

    @Test
    void acceptsAFieldItDoesNotKnow() {
        EXPECTED.forEach((name, expected) -> {
            ObjectNode body = Contracts.json(Contracts.body(TOPIC, name)).put("addedLater", "x");
            body.path("items").forEach(item -> ((ObjectNode) item).put("addedLater", "x"));

            assertThat(parser.parse(body.toString())).as(name).isEqualTo(expected);
        });
    }

    private static UUID id(int n) {
        return UUID.fromString("c0000000-0000-4000-8000-%012d".formatted(n));
    }
}
