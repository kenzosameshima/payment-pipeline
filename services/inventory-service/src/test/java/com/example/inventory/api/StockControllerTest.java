package com.example.inventory.api;

import com.example.inventory.commands.InventoryCommandHandler;
import com.example.inventory.stock.StockLevel;
import com.example.inventory.support.Commands;
import com.example.inventory.support.PostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static com.example.inventory.support.Commands.item;
import static com.example.inventory.support.Commands.sku;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class StockControllerTest {

    @Autowired
    private TestRestTemplate http;

    @Autowired
    private InventoryCommandHandler handler;

    @Test
    void setsAndReadsStock() {
        String sku = sku("API");

        ResponseEntity<StockLevel> created = put(sku, 25);
        ResponseEntity<StockLevel> read = http.getForEntity("/api/v1/stock/" + sku, StockLevel.class);

        assertThat(created.getStatusCode().value()).isEqualTo(200);
        assertThat(created.getBody()).isEqualTo(new StockLevel(sku, 25, 0));
        assertThat(read.getBody()).isEqualTo(new StockLevel(sku, 25, 0));
    }

    @Test
    void restockingKeepsWhatIsReservedForOrders() {
        String sku = sku("API");
        put(sku, 10);
        handler.handle(Commands.reserve(UUID.randomUUID(), item(sku, 4)));

        ResponseEntity<StockLevel> restocked = put(sku, 50);

        assertThat(restocked.getBody()).as("the free quantity is set, the held quantity is left alone").isEqualTo(new StockLevel(sku, 50, 4));
    }

    @Test
    void listsStockLevels() {
        String sku = sku("LIST");
        put(sku, 3);

        ResponseEntity<StockLevel[]> all = http.getForEntity("/api/v1/stock", StockLevel[].class);

        assertThat(all.getBody()).contains(new StockLevel(sku, 3, 0));
    }

    @Test
    void answersNotFoundForASkuThatIsNotStocked() {
        ResponseEntity<String> response = http.getForEntity("/api/v1/stock/" + sku("MISSING"), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void answersBadRequestNotServerErrorForASkuLongerThanTheLimit() {
        String tooLong = "S".repeat(65);

        ResponseEntity<String> read = http.getForEntity("/api/v1/stock/" + tooLong, String.class);
        ResponseEntity<String> write = http.exchange("/api/v1/stock/" + tooLong, HttpMethod.PUT,
                new HttpEntity<>(Map.of("available", 1)), String.class);

        assertThat(read.getStatusCode().value()).isEqualTo(400);
        assertThat(write.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void refusesANegativeOrMissingQuantity() {
        String sku = sku("BAD");

        ResponseEntity<String> negative = http.exchange("/api/v1/stock/" + sku, HttpMethod.PUT,
                new HttpEntity<>(Map.of("available", -1)), String.class);
        ResponseEntity<String> missing = http.exchange("/api/v1/stock/" + sku, HttpMethod.PUT,
                new HttpEntity<>(Map.of()), String.class);

        assertThat(negative.getStatusCode().value()).isEqualTo(400);
        assertThat(missing.getStatusCode().value()).isEqualTo(400);
        assertThat(http.getForEntity("/api/v1/stock/" + sku, String.class).getStatusCode().value()).as("nothing was created").isEqualTo(404);
    }

    private ResponseEntity<StockLevel> put(String sku, int available) {
        return http.exchange("/api/v1/stock/" + sku, HttpMethod.PUT,
                new HttpEntity<>(Map.of("available", available)), StockLevel.class);
    }
}
