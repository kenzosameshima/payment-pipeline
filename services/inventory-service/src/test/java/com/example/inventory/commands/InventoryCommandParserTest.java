package com.example.inventory.commands;

import com.example.inventory.stock.Item;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InventoryCommandParserTest {

    private final InventoryCommandParser parser = new InventoryCommandParser(new ObjectMapper());

    private final UUID commandId = UUID.randomUUID();
    private final UUID orderId = UUID.randomUUID();

    @Test
    void parsesAReservationWithItsItemsSortedBySku() {
        InventoryCommand command = parser.parse(reserve("[{\"sku\":\"B-2\",\"quantity\":3},{\"sku\":\"A-1\",\"quantity\":1}]"));

        assertThat(command.commandId()).isEqualTo(commandId);
        assertThat(command.type()).isEqualTo(CommandType.RESERVE_STOCK);
        assertThat(command.orderId()).isEqualTo(orderId);
        assertThat(command.items()).containsExactly(new Item("A-1", 1), new Item("B-2", 3));
    }

    @Test
    void readsARepeatedSkuAsTheSumOfItsLines() {
        InventoryCommand command = parser.parse(reserve("[{\"sku\":\"A\",\"quantity\":2},{\"sku\":\"A\",\"quantity\":3}]"));

        assertThat(command.items()).containsExactly(new Item("A", 5));
    }

    @Test
    void parsesAReleaseWithoutItems() {
        InventoryCommand command = parser.parse(simple("ReleaseStock"));

        assertThat(command.type()).isEqualTo(CommandType.RELEASE_STOCK);
        assertThat(command.items()).isEmpty();
    }

    @Test
    void ignoresFieldsAddedByALaterVersionOfTheSender() {
        String body = simple("ReleaseStock").replace("}", ",\"warehouse\":\"north\"}");

        assertThat(parser.parse(body).orderId()).isEqualTo(orderId);
    }

    @Test
    void rejectsAnUnknownCommandTypeBecauseDroppingItWouldLeaveTheSenderWaiting() {
        assertThatThrownBy(() -> parser.parse(simple("MoveStock")))
                .isInstanceOf(MalformedCommandException.class)
                .hasMessageContaining("Unknown command type 'MoveStock'");
    }

    @Test
    void rejectsAMessageThatIsNotJsonOrIsEmpty() {
        assertThatThrownBy(() -> parser.parse("this is not json")).isInstanceOf(MalformedCommandException.class)
                .hasMessageContaining("not a valid inventory command");
        assertThatThrownBy(() -> parser.parse(" ")).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(null)).isInstanceOf(MalformedCommandException.class);
    }

    @Test
    void rejectsACommandWithoutAnIdOrAnOrder() {
        assertThatThrownBy(() -> parser.parse("{\"commandType\":\"ReleaseStock\",\"orderId\":\"" + orderId + "\"}"))
                .isInstanceOf(MalformedCommandException.class).hasMessageContaining("commandId");
        assertThatThrownBy(() -> parser.parse("{\"commandId\":\"" + commandId + "\",\"commandType\":\"ReleaseStock\"}"))
                .isInstanceOf(MalformedCommandException.class).hasMessageContaining("orderId");
    }

    @Test
    void rejectsAReservationWithoutItems() {
        assertThatThrownBy(() -> parser.parse(simple("ReserveStock"))).isInstanceOf(MalformedCommandException.class)
                .hasMessageContaining("items");
        assertThatThrownBy(() -> parser.parse(reserve("[]"))).isInstanceOf(MalformedCommandException.class);
    }

    @Test
    void rejectsAnItemWithoutAUsableSkuOrQuantity() {
        assertThatThrownBy(() -> parser.parse(reserve("[{\"quantity\":1}]"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(reserve("[{\"sku\":\" \",\"quantity\":1}]"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(reserve("[{\"sku\":\"" + "X".repeat(65) + "\",\"quantity\":1}]"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(reserve("[{\"sku\":\"A\"}]"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(reserve("[{\"sku\":\"A\",\"quantity\":0}]"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(reserve("[{\"sku\":\"A\",\"quantity\":-3}]"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(reserve("[{\"sku\":\"A\",\"quantity\":2000000}]"))).isInstanceOf(MalformedCommandException.class);
    }

    @Test
    void rejectsARepeatedSkuWhoseTotalIsTooLarge() {
        assertThatThrownBy(() -> parser.parse(reserve("[{\"sku\":\"A\",\"quantity\":600000},{\"sku\":\"A\",\"quantity\":600000}]")))
                .isInstanceOf(MalformedCommandException.class)
                .hasMessageContaining("total quantity");
    }

    @Test
    void rejectsTooManyItems() {
        StringBuilder items = new StringBuilder("[");
        for (int i = 0; i <= InventoryCommandParser.MAX_ITEMS; i++) {
            items.append(i == 0 ? "" : ",").append("{\"sku\":\"SKU-").append(i).append("\",\"quantity\":1}");
        }
        items.append("]");

        assertThatThrownBy(() -> parser.parse(reserve(items.toString()))).isInstanceOf(MalformedCommandException.class)
                .hasMessageContaining("at most");
    }

    private String reserve(String items) {
        return "{\"commandId\":\"" + commandId + "\",\"commandType\":\"ReserveStock\",\"orderId\":\"" + orderId + "\",\"items\":" + items + "}";
    }

    private String simple(String type) {
        return "{\"commandId\":\"" + commandId + "\",\"commandType\":\"" + type + "\",\"orderId\":\"" + orderId + "\"}";
    }
}
