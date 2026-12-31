package com.example.orders.api;

import com.example.orders.support.PostgresTestConfig;
import com.example.orders.support.Prices;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;

/** The HTTP API against a real PostgreSQL. The relay, listener and timeout scan are off: only the API is in play. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false"
})
@AutoConfigureObservability
@Import(PostgresTestConfig.class)
class OrderApiTest {

    private static final String ORDER = """
            {"items":[{"sku":"WIDGET-1","quantity":2},{"sku":"GADGET-9","quantity":1}],"amount":"125.5","currency":"USD"}""";

    /** Sends every request with a token that may do everything; who may do what is in OrderAccessTest. */
    private TestRestTemplate http;

    @Autowired
    private JdbcTemplate jdbc;

    private ScheduledExecutorService scheduler;

    @BeforeEach
    void setPrices() {
        Prices.set(jdbc, "WIDGET-1", "USD", "50.25");
        Prices.set(jdbc, "GADGET-9", "USD", "25");
        Prices.set(jdbc, "A", "EUR", "2");
        Prices.set(jdbc, "SPROCKET-3", "EUR", "1.50");
        Prices.set(jdbc, "B", "EUR", "2");
    }

    @Autowired
    void callAsSomebodyWhoMayDoEverything(TestRestTemplate anonymous) {
        http = as(anonymous, "olga", "orders:write", "orders:read", "orders:operate", "metrics:read");
    }

    @Autowired
    void useTheSchedulerOf(ThreadPoolTaskScheduler taskScheduler) {
        scheduler = taskScheduler.getScheduledExecutor();
    }

    @Test
    void acceptsAnOrderAndStartsItsSaga() {
        ResponseEntity<String> response = post(key(), ORDER);

        assertThat(response.getStatusCode().value()).as("accepted, not yet confirmed").isEqualTo(202);
        String id = JsonPath.read(response.getBody(), "$.id");
        assertThat(response.getHeaders().getLocation()).hasToString("/api/v1/orders/" + id);
        assertThat(JsonPath.<String>read(response.getBody(), "$.status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(response.getBody()).contains("\"amount\":125.5000").contains("\"currency\":\"USD\"");
        assertThat(JsonPath.<List<String>>read(response.getBody(), "$.items[*].sku")).containsExactly("GADGET-9", "WIDGET-1");
        assertThat(JsonPath.<String>read(response.getBody(), "$.createdAt")).endsWith("Z");
        assertThat(response.getBody()).contains("\"paymentId\":null").contains("\"failureReason\":null");
        assertThat(jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ?::uuid", String.class, id))
                .as("the saga's first command was written with the order").containsExactly("AuthorizePayment");
    }

    @Test
    void addsUpTheLinesOfARepeatedSku() {
        String body = """
                {"items":[{"sku":"A","quantity":2},{"sku":"B","quantity":1},{"sku":"A","quantity":3}],"amount":"12","currency":"EUR"}""";

        ResponseEntity<String> response = post(key(), body);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(JsonPath.<List<Integer>>read(response.getBody(), "$.items[*].quantity")).containsExactly(5, 1);
    }

    // ---- idempotency ---------------------------------------------------------------------------------------------

    @Test
    void replayingARequestReturnsTheSameOrderByteForByte() {
        String key = key();

        ResponseEntity<String> first = post(key, ORDER);
        ResponseEntity<String> replay = post(key, ORDER);

        assertThat(replay.getStatusCode().value()).isEqualTo(202);
        assertThat(replay.getBody()).as("raw text, not parsed JSON").isEqualTo(first.getBody());
        String id = JsonPath.read(first.getBody(), "$.id");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE idempotency_key = ?", Long.class, key)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ?::uuid", Long.class, id))
                .as("one saga, not two").isEqualTo(1L);
    }

    @Test
    void aReplayIsRecognisedWhateverOrderTheLinesAreSentIn() {
        String key = key();
        String reordered = """
                {"items":[{"sku":"GADGET-9","quantity":1},{"sku":"WIDGET-1","quantity":2}],"amount":"125.50","currency":"USD"}""";

        ResponseEntity<String> first = post(key, ORDER);
        ResponseEntity<String> replay = post(key, reordered);

        assertThat(replay.getBody()).isEqualTo(first.getBody());
    }

    @Test
    void reusingAKeyForADifferentRequestIsRefused() {
        String key = key();
        post(key, ORDER);

        ResponseEntity<String> other = post(key, ORDER.replace("\"amount\":\"125.5\"", "\"amount\":\"999\""));

        assertThat(other.getStatusCode().value()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE idempotency_key = ?", Long.class, key)).isEqualTo(1L);
    }

    @Test
    void manyConcurrentRequestsWithOneKeyCreateOneOrder() throws Exception {
        String key = key();
        int callers = 30;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        List<ResponseEntity<String>> responses = new ArrayList<>();
        try {
            CountDownLatch ready = new CountDownLatch(callers);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return post(key, ORDER);
                }));
            }
            ready.await();
            go.countDown();
            for (Future<ResponseEntity<String>> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(responses).extracting(r -> r.getStatusCode().value()).containsOnly(202);
        Set<String> bodies = responses.stream().map(ResponseEntity::getBody).collect(Collectors.toSet());
        assertThat(bodies).as("every caller is told about the same order, identically").hasSize(1);
        String id = JsonPath.read(bodies.iterator().next(), "$.id");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE idempotency_key = ?", Long.class, key)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ?::uuid", Long.class, id)).isEqualTo(1L);
    }

    // ---- validation ----------------------------------------------------------------------------------------------

    @Test
    void refusesRequestsThatCannotBeOrders() {
        assertThat(post(key(), "{\"items\":[],\"amount\":\"10\",\"currency\":\"USD\"}").getStatusCode().value()).as("no items").isEqualTo(400);
        assertThat(post(key(), "{\"amount\":\"10\",\"currency\":\"USD\"}").getStatusCode().value()).as("items missing").isEqualTo(400);
        assertThat(post(key(), ORDER.replace("\"USD\"", "\"usd\"")).getStatusCode().value()).as("currency").isEqualTo(400);
        assertThat(post(key(), ORDER.replace("\"125.5\"", "\"0\"")).getStatusCode().value()).as("zero amount").isEqualTo(400);
        assertThat(post(key(), ORDER.replace("\"125.5\"", "\"10.12345\"")).getStatusCode().value()).as("more decimals than are stored").isEqualTo(400);
        assertThat(post(key(), ORDER.replace("\"125.5\"", "\"10.123\"")).getStatusCode().value()).as("more decimals than USD has").isEqualTo(400);
        assertThat(post(key(), ORDER.replace("USD", "JPY")).getStatusCode().value()).as("JPY has no decimals").isEqualTo(400);
        assertThat(post(key(), ORDER.replace("USD", "ZZZ")).getStatusCode().value()).as("not a currency").isEqualTo(400);
        assertThat(post(key(), ORDER.replace("\"quantity\":2", "\"quantity\":0")).getStatusCode().value()).as("zero quantity").isEqualTo(400);
        assertThat(post(key(), ORDER.replace("WIDGET-1", " ")).getStatusCode().value()).as("blank sku").isEqualTo(400);
        assertThat(post(key(), "not json").getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void refusesALineThatAddsUpToTooMuchOfOneSku() {
        String body = """
                {"items":[{"sku":"A","quantity":600000},{"sku":"A","quantity":600000}],"amount":"10","currency":"USD"}""";

        ResponseEntity<String> response = post(key(), body);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).contains("add up to 1200000");
    }

    @Test
    void refusesARequestWithoutAUsableIdempotencyKey() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        ResponseEntity<String> missing = http.postForEntity("/api/v1/orders", new HttpEntity<>(ORDER, headers), String.class);
        ResponseEntity<String> tooLong = post("k".repeat(129), ORDER);

        assertThat(missing.getStatusCode().value()).isEqualTo(400);
        assertThat(tooLong.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void refusesAnIdempotencyKeyThatIsNotPrintableText() {
        assertThat(post("key\twith-a-tab", ORDER).getStatusCode().value()).isEqualTo(400);
        assertThat(post("key with spaces " + UUID.randomUUID(), ORDER).getStatusCode().value()).as("spaces were always allowed").isEqualTo(202);
    }

    /** Refused for what it is, before anybody looks for its price: the answer must not repeat it, nor the database choke on it. */
    @Test
    void refusesASkuThatIsNotAName() {
        for (String sku : List.of("WIDGET\\u0000", "WIDGET\\n1", "WIDGET\\u007f", "WIDGET\\u0085", "WIDGET\\u2028",
                "WIDGET\\u2029", "WIDGET\\u200f1", "WIDGET\\u202e1", "WIDGET\\u20661", "../WIDGET-1", "WIDGET/1", "WIDGET\\\\1", ".", "..")) {
            ResponseEntity<String> response = post(key(), ORDER.replace("WIDGET-1", sku));

            assertThat(response.getStatusCode().value()).as(sku).isEqualTo(400);
            assertThat(response.getBody()).as(sku).doesNotContain("Not sold in");
        }
    }

    // ---- reading -------------------------------------------------------------------------------------------------

    @Test
    void returnsAnOrderByIdTheSameWayItWasCreated() {
        ResponseEntity<String> created = post(key(), ORDER);
        String id = JsonPath.read(created.getBody(), "$.id");

        ResponseEntity<String> read = http.getForEntity("/api/v1/orders/" + id, String.class);

        assertThat(read.getStatusCode().value()).isEqualTo(200);
        assertThat(read.getBody()).isEqualTo(created.getBody());
    }

    @Test
    void answersNotFoundForAnUnknownOrder() {
        assertThat(http.getForEntity("/api/v1/orders/" + UUID.randomUUID(), String.class).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void listsTheMostRecentOrdersInAStatus() {
        String id = JsonPath.read(post(key(), ORDER).getBody(), "$.id");

        ResponseEntity<String> waiting = http.getForEntity("/api/v1/orders?status=AWAITING_PAYMENT&limit=200", String.class);
        ResponseEntity<String> needAttention = http.getForEntity("/api/v1/orders?status=NEEDS_ATTENTION", String.class);

        assertThat(JsonPath.<List<String>>read(waiting.getBody(), "$[*].id")).contains(id);
        assertThat(JsonPath.<List<String>>read(needAttention.getBody(), "$[*].id")).doesNotContain(id);
    }

    @Test
    void listsEachOrderWithItsOwnItems() {
        String two = JsonPath.read(post(key(), ORDER).getBody(), "$.id");
        String one = JsonPath.read(post(key(), """
                {"items":[{"sku":"SPROCKET-3","quantity":7}],"amount":"10.50","currency":"EUR"}""").getBody(), "$.id");

        String listed = http.getForEntity("/api/v1/orders?status=AWAITING_PAYMENT&limit=200", String.class).getBody();

        assertThat(JsonPath.<List<String>>read(listed, "$[?(@.id=='" + two + "')].items[*].sku")).containsExactly("GADGET-9", "WIDGET-1");
        assertThat(JsonPath.<List<String>>read(listed, "$[?(@.id=='" + one + "')].items[*].sku")).containsExactly("SPROCKET-3");
        assertThat(JsonPath.<List<Integer>>read(listed, "$[?(@.id=='" + one + "')].items[*].quantity")).containsExactly(7);
    }

    @Test
    void refusesAListWithoutAKnownStatusOrWithAnAbsurdLimit() {
        assertThat(http.getForEntity("/api/v1/orders", String.class).getStatusCode().value()).isEqualTo(400);
        assertThat(http.getForEntity("/api/v1/orders?status=SOMETHING", String.class).getStatusCode().value()).isEqualTo(400);
        assertThat(http.getForEntity("/api/v1/orders?status=CONFIRMED&limit=100000", String.class).getStatusCode().value()).isEqualTo(400);
    }

    // ---- operations ----------------------------------------------------------------------------------------------

    @Test
    void exposesTheSagaHealthMetricsToPrometheus() {
        post(key(), ORDER);

        String scrape = http.getForObject("/actuator/prometheus", String.class);

        assertThat(scrape)
                .contains("orders_by_status{application=\"order-service\",status=\"NEEDS_ATTENTION\"}")
                .contains("orders_by_status{application=\"order-service\",status=\"AWAITING_PAYMENT\"}")
                .contains("orders_placed_total{application=\"order-service\"}");
        assertThat(http.getForEntity("/actuator/health/readiness", String.class).getStatusCode().value()).isEqualTo(200);
    }

    /** The relay can wait seconds for the broker; the timeout scan must not wait with it. */
    @Test
    void aScheduledTaskThatBlocksDoesNotHoldUpTheOthers() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch otherRan = new CountDownLatch(1);
        try {
            scheduler.schedule(() -> {
                release.await();
                return null;
            }, 0, TimeUnit.MILLISECONDS);
            scheduler.schedule(otherRan::countDown, 0, TimeUnit.MILLISECONDS);

            assertThat(otherRan.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }

    private ResponseEntity<String> post(String idempotencyKey, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        return http.postForEntity("/api/v1/orders", new HttpEntity<>(body, headers), String.class);
    }

    private static String key() {
        return "order-" + UUID.randomUUID();
    }
}
