package com.example.inventory.api;

import com.example.inventory.InventoryServiceApplication;
import com.example.inventory.commands.InventoryCommandHandler;
import com.example.inventory.stock.StockLevel;
import com.example.inventory.support.Commands;
import com.example.inventory.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static com.example.inventory.support.Commands.item;
import static com.example.inventory.support.Commands.sku;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class StockControllerTest {

    @Autowired
    private TestRestTemplate anonymous;

    /** Sends every request with a token that may read and set stock. */
    private TestRestTemplate http;

    @Autowired
    private InventoryCommandHandler handler;

    @BeforeEach
    void callAsAnOperator() {
        http = as(anonymous, "olga", "stock:operate");
    }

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
        assertThat(JsonPath.<String>read(response.getBody(), "$.detail")).as("does not repeat what was asked for").isEqualTo("Stock record not found");
    }

    @Test
    void answersBadRequestForASkuThatIsNotAName() {
        for (String bad : List.of("SKU\u0001", "SKU\u007f", "SKU\u0085", "SKU\u2028", "SKU\u2029", "SKU\u200F1", "SKU\u202E1", "SKU\u20661")) {
            ResponseEntity<String> read = http.getForEntity("/api/v1/stock/{sku}", String.class, bad);
            ResponseEntity<String> write = http.exchange("/api/v1/stock/{sku}", HttpMethod.PUT, new HttpEntity<>(Map.of("available", 1)), String.class, bad);

            assertThat(read.getStatusCode().value()).isEqualTo(400);
            assertThat(write.getStatusCode().value()).isEqualTo(400);
        }
    }

    @Test
    void answersBadRequestForABodyItCannotRead() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String path = "/api/v1/stock/" + sku("BAD");

        for (String body : List.of("{not json", "", "{\"available\":\"many\"}")) {
            ResponseEntity<String> response = http.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers), String.class);

            assertThat(response.getStatusCode().value()).as(body).isEqualTo(400);
            assertThat(response.getHeaders().getContentType()).as(body).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
            assertThat(JsonPath.<String>read(response.getBody(), "$.detail")).as(body).isEqualTo("The request body is missing or is not valid");
        }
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

    // ---- access --------------------------------------------------------------------------------------------------

    @Test
    void readingStockNeedsAScopeForIt() {
        String sku = sku("READ");
        put(sku, 1);

        for (String path : List.of("/api/v1/stock", "/api/v1/stock/" + sku)) {
            assertThat(status(anonymous, path)).as(path).isEqualTo(401);
            assertThat(status(as(anonymous, "alice", "orders:read"), path)).as(path).isEqualTo(403);
            assertThat(status(as(anonymous, "alice", "stock:read"), path)).as(path).isEqualTo(200);
        }
    }

    @Test
    void settingStockNeedsMoreThanReadingIt() {
        String sku = sku("WRITE");
        HttpEntity<Map<String, Integer>> body = new HttpEntity<>(Map.of("available", 5));

        ResponseEntity<String> withoutToken = anonymous.exchange("/api/v1/stock/" + sku, HttpMethod.PUT, body, String.class);
        ResponseEntity<String> asReader = as(anonymous, "alice", "stock:read").exchange("/api/v1/stock/" + sku, HttpMethod.PUT, body, String.class);

        assertThat(withoutToken.getStatusCode().value()).isEqualTo(401);
        assertThat(asReader.getStatusCode().value()).isEqualTo(403);
        assertThat(status(http, "/api/v1/stock/" + sku)).as("nothing was created").isEqualTo(404);
    }

    @Test
    void aRouteNobodyConfiguredIsDenied() {
        assertThat(status(anonymous, "/actuator/info")).isEqualTo(401);
        assertThat(status(http, "/actuator/info")).isEqualTo(403);
        assertThat(http.exchange("/api/v1/stock/" + sku("DEL"), HttpMethod.DELETE, null, String.class).getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void healthIsPublic() {
        assertThat(status(anonymous, "/actuator/health/readiness")).isEqualTo(200);
    }

    @Test
    void aRefusalLooksLikeTheServicesOtherErrors() {
        String notFound = http.getForEntity("/api/v1/stock/" + sku("MISSING"), String.class).getBody();
        String unauthenticated = anonymous.getForEntity("/api/v1/stock", String.class).getBody();

        assertThat(notFound).contains("\"status\":404", "\"title\":\"Not Found\"", "\"instance\":");
        assertThat(unauthenticated).contains("\"status\":401", "\"title\":\"Unauthorized\"", "\"instance\":");
        assertThat(as(anonymous, "alice", "orders:read").getForEntity("/api/v1/stock", String.class).getBody())
                .contains("\"status\":403", "\"title\":\"Forbidden\"", "\"instance\":");
    }

    /** Everything else it needs is there, so the key is what stops it. */
    @Test
    void theServiceDoesNotStartWithoutAKey() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(InventoryServiceApplication.class, PostgresTestConfig.class)
                .run("--server.port=0", "--spring.security.oauth2.resourceserver.jwt.public-key-location="))
                .hasStackTraceContaining("There is no key to verify tokens with");
    }

    private static int status(TestRestTemplate http, String path) {
        return http.getForEntity(path, String.class).getStatusCode().value();
    }

    private ResponseEntity<StockLevel> put(String sku, int available) {
        return http.exchange("/api/v1/stock/" + sku, HttpMethod.PUT,
                new HttpEntity<>(Map.of("available", available)), StockLevel.class);
    }
}
