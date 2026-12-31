package com.example.inventory.api;

import com.example.inventory.commands.InventoryCommandHandler;
import com.example.inventory.support.Commands;
import com.example.inventory.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.example.httpsecurity.test.TestTokens.as;
import static com.example.inventory.support.Commands.item;
import static com.example.inventory.support.Commands.sku;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Who set which stock can be told afterwards, and nobody can rewrite it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class StockHistoryTest {

    @Autowired
    private TestRestTemplate anonymous;
    @Autowired
    private InventoryCommandHandler handler;
    @Autowired
    private JdbcTemplate jdbc;

    private TestRestTemplate olga;
    private TestRestTemplate otto;

    @BeforeEach
    void operators() {
        olga = as(anonymous, "olga", "stock:operate");
        otto = as(anonymous, "otto", "stock:operate");
    }

    @Test
    void whoSetTheStockToWhatIsKept() {
        String sku = sku("HISTORY");
        put(olga, sku, 25);
        put(otto, sku, 40);
        put(olga, sku, 40);

        List<Map<String, Object>> history = history(sku);

        assertThat(history).extracting(change -> change.get("availableBefore") + " > " + change.get("availableAfter") + " by " + change.get("changedBy"))
                .as("oldest first").containsExactly("null > 25 by olga", "25 > 40 by otto", "40 > 40 by olga");
        assertThat(history.getFirst()).containsOnlyKeys("availableBefore", "availableAfter", "changedBy", "changedAt");
        assertThat(OffsetDateTime.parse((String) history.getFirst().get("changedAt")))
                .isEqualTo(jdbc.queryForObject("SELECT min(changed_at) FROM stock_changes WHERE sku = ?", OffsetDateTime.class, sku));
    }

    /** Orders move the free quantity too. What is recorded is what it was at that moment, not what was set last. */
    @Test
    void theQuantityBeforeIsWhatOrdersHadLeft() {
        String sku = sku("HISTORY");
        put(olga, sku, 10);
        handler.handle(Commands.reserve(UUID.randomUUID(), item(sku, 4)));

        put(olga, sku, 50);

        assertThat(history(sku).getLast()).containsEntry("availableBefore", 6).containsEntry("availableAfter", 50);
    }

    /** Whatever order they are applied in, each change starts where the one before it ended, and only one creates the SKU. */
    @Test
    void changesMadeAtTheSameTimeFormOneChain() throws Exception {
        String sku = sku("RACE");
        int writers = 20;
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(writers)) {
            List<Future<Integer>> answers = new ArrayList<>();
            for (int i = 1; i <= writers; i++) {
                int available = i;
                answers.add(pool.submit(() -> {
                    go.await();
                    return put(olga, sku, available).getStatusCode().value();
                }));
            }
            go.countDown();
            for (Future<Integer> answer : answers) {
                assertThat(answer.get()).isEqualTo(200);
            }
        }

        List<Map<String, Object>> history = history(sku);
        assertThat(history).hasSize(writers);
        Object expected = null;
        for (Map<String, Object> change : history) {
            assertThat(change.get("availableBefore")).isEqualTo(expected);
            expected = change.get("availableAfter");
        }
        assertThat(jdbc.queryForObject("SELECT available FROM stock WHERE sku = ?", Integer.class, sku)).isEqualTo(expected);
    }

    @Test
    void whatIsWrittenStays() {
        put(olga, sku("HISTORY"), 1);

        for (String change : List.of("UPDATE stock_changes SET changed_by = 'somebody else'", "DELETE FROM stock_changes", "TRUNCATE stock_changes")) {
            assertThatThrownBy(() -> jdbc.execute(change)).as(change).isInstanceOf(DataAccessException.class).hasMessageContaining("only ever added to");
        }
    }

    /** The two are one change: if it cannot be recorded, the stock is not set. */
    @Test
    void stockIsNotSetIfItCannotBeRecorded() {
        String sku = sku("HISTORY");
        put(olga, sku, 7);
        jdbc.execute("ALTER TABLE stock_changes ADD CONSTRAINT refuses_test_value CHECK (available_after <> 424242)");
        try {
            assertThat(put(olga, sku, 424242).getStatusCode().value()).isEqualTo(500);
        } finally {
            jdbc.execute("ALTER TABLE stock_changes DROP CONSTRAINT refuses_test_value");
        }

        assertThat(jdbc.queryForObject("SELECT available FROM stock WHERE sku = ?", Integer.class, sku)).isEqualTo(7);
        assertThat(history(sku)).hasSize(1);
    }

    @Test
    void onlyOperatorsReadIt() {
        String sku = sku("HISTORY");
        put(olga, sku, 1);
        String path = "/api/v1/stock/" + sku + "/history";

        assertThat(status(anonymous, path)).isEqualTo(401);
        assertThat(status(as(anonymous, "alice", "stock:read"), path)).isEqualTo(403);
        assertThat(status(olga, path)).isEqualTo(200);
        assertThat(status(olga, "/api/v1/stock/" + sku("MISSING") + "/history")).isEqualTo(404);
        assertThat(status(olga, "/api/v1/stock/" + "S".repeat(65) + "/history")).isEqualTo(400);
    }

    private static int status(TestRestTemplate http, String path) {
        return http.getForEntity(path, String.class).getStatusCode().value();
    }

    private List<Map<String, Object>> history(String sku) {
        ResponseEntity<String> response = olga.getForEntity("/api/v1/stock/" + sku + "/history", String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return JsonPath.read(response.getBody(), "$");
    }

    private static ResponseEntity<String> put(TestRestTemplate operator, String sku, int available) {
        return operator.exchange("/api/v1/stock/" + sku, HttpMethod.PUT, new HttpEntity<>(Map.of("available", available)), String.class);
    }
}
