package com.example.orders.api;

import com.example.orders.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;

/** What an order costs is decided here, never by who places it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false"
})
@Import(PostgresTestConfig.class)
class OrderPricingTest {

    @Autowired
    private TestRestTemplate anonymous;
    @Autowired
    private JdbcTemplate jdbc;

    private final String sku = "SKU-" + UUID.randomUUID();
    private final String other = "SKU-" + UUID.randomUUID();
    private TestRestTemplate customer;
    private TestRestTemplate merchant;

    @BeforeEach
    void setUp() {
        customer = as(anonymous, "alice", "orders:write", "orders:read");
        merchant = as(anonymous, "paula", "prices:operate");
    }

    // ---- what is charged ---------------------------------------------------------------------------------------

    @Test
    void anOrderCostsWhatItsItemsCost() {
        price(sku, "USD", "50.25");
        price(other, "USD", "25");

        ResponseEntity<String> placed = place(key(), items(sku, 2, other, 1), null, "USD");

        assertThat(placed.getStatusCode().value()).isEqualTo(202);
        assertThat(placed.getBody()).contains("\"amount\":125.5000");
        assertThat(JsonPath.<List<Double>>read(placed.getBody(), "$.items[?(@.sku=='" + sku + "')].unitPrice")).containsExactly(50.25);
        assertThat(JsonPath.<String>read(jdbc.queryForObject("SELECT payload FROM outbox_events WHERE aggregate_id = ?::uuid", String.class,
                JsonPath.<String>read(placed.getBody(), "$.id")), "$.amount")).as("what the payment service is asked to take").isEqualTo("125.5000");
    }

    @Test
    void aCustomerCannotChooseWhatToPay() {
        price(sku, "USD", "50.25");
        String key = key();

        ResponseEntity<String> refused = place(key, items(sku, 2), "0.01", "USD");

        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(JsonPath.<String>read(refused.getBody(), "$.amount")).as("so that the customer can be asked again").isEqualTo("100.50");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE idempotency_key = ?", Long.class, key)).isZero();
        assertThat(place(key, items(sku, 2), "100.5", "USD").getStatusCode().value()).as("the key was not used up").isEqualTo(202);
    }

    @Test
    void whatHasNoPriceInTheCurrencyCannotBeOrdered() {
        price(sku, "USD", "50.25");

        ResponseEntity<String> unknown = place(key(), items(sku, 1, other, 1), null, "USD");
        ResponseEntity<String> otherCurrency = place(key(), items(sku, 1), null, "EUR");

        assertThat(unknown.getStatusCode().value()).isEqualTo(400);
        assertThat(unknown.getBody()).contains(other).doesNotContain(sku);
        assertThat(otherCurrency.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void anAmountTooLargeToChargeIsRefused() {
        price(sku, "USD", "999999999999");

        assertThat(place(key(), items(sku, 1_000_000), null, "USD").getStatusCode().value()).isEqualTo(400);
    }

    // ---- when the price changes --------------------------------------------------------------------------------

    @Test
    void aNewPriceIsForNewOrdersOnly() {
        price(sku, "USD", "10");
        String key = key();
        ResponseEntity<String> before = place(key, items(sku, 3), "30", "USD");
        price(sku, "USD", "12");

        ResponseEntity<String> retry = place(key, items(sku, 3), "30", "USD");
        ResponseEntity<String> outdated = place(key(), items(sku, 3), "30", "USD");
        ResponseEntity<String> after = place(key(), items(sku, 3), null, "USD");

        assertThat(retry.getStatusCode().value()).as("a client that lost the answer gets it, whatever the price is now").isEqualTo(202);
        assertThat(retry.getBody()).isEqualTo(before.getBody()).contains("\"unitPrice\":10.0000");
        assertThat(outdated.getStatusCode().value()).isEqualTo(409);
        assertThat(after.getBody()).contains("\"amount\":36.0000");
    }

    @Test
    void whoSetWhichPriceIsKept() {
        price(sku, "USD", "10");
        price(sku, "USD", "12");
        price(sku, "JPY", "1500");

        assertThat(jdbc.queryForList("SELECT set_by || ' ' || currency || ' ' || unit_price FROM prices WHERE sku = ? ORDER BY id", String.class, sku))
                .containsExactly("paula USD 10.0000", "paula USD 12.0000", "paula JPY 1500.0000");
        String current = customer.getForObject("/api/v1/prices/" + sku, String.class);
        assertThat(JsonPath.<List<String>>read(current, "$[*].currency")).containsExactly("JPY", "USD");
        assertThat(JsonPath.<List<Double>>read(current, "$[*].unitPrice")).containsExactly(1500.0, 12.0);
        assertThat(current).as("not the customer's business").doesNotContain("paula");
    }

    // ---- who and what ------------------------------------------------------------------------------------------

    @Test
    void onlyWhoMaySetPricesSetsThem() {
        for (TestRestTemplate caller : List.of(customer, as(anonymous, "olga", "orders:operate"))) {
            assertThat(put(caller, sku, "USD", "0.01").getStatusCode().value()).isEqualTo(403);
        }
        assertThat(put(anonymous, sku, "USD", "0.01").getStatusCode().value()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM prices WHERE sku = ?", Long.class, sku)).isZero();
    }

    @Test
    void refusesWhatCannotBeAPrice() {
        assertThat(put(merchant, sku, "USD", "0").getStatusCode().value()).as("free").isEqualTo(400);
        assertThat(put(merchant, sku, "USD", "-1").getStatusCode().value()).as("negative").isEqualTo(400);
        assertThat(put(merchant, sku, "USD", "1.005").getStatusCode().value()).as("more decimals than USD has").isEqualTo(400);
        assertThat(put(merchant, sku, "JPY", "1.5").getStatusCode().value()).as("JPY has none").isEqualTo(400);
        assertThat(put(merchant, sku, "ZZZ", "1").getStatusCode().value()).as("not a currency").isEqualTo(400);
        assertThat(put(merchant, sku, "usd", "1").getStatusCode().value()).as("not a code").isEqualTo(400);
    }

    @Test
    void refusesASkuThatIsNotAName() {
        for (String bad : List.of("SKU\u0001", "SKU\u007f", "SKU\u0085", "SKU\u2028", "SKU\u2029", "SKU\u200F1", "SKU\u202E1", "SKU\u20661")) {
            assertThat(merchant.exchange("/api/v1/prices/{sku}/USD", HttpMethod.PUT, json("{\"unitPrice\":\"1\"}", null), String.class, bad)
                    .getStatusCode().value()).as("setting").isEqualTo(400);
            assertThat(customer.getForEntity("/api/v1/prices/{sku}", String.class, bad).getStatusCode().value()).as("reading").isEqualTo(400);
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------------------

    private void price(String sku, String currency, String unitPrice) {
        assertThat(put(merchant, sku, currency, unitPrice).getStatusCode().value()).isEqualTo(200);
    }

    private static ResponseEntity<String> put(TestRestTemplate caller, String sku, String currency, String unitPrice) {
        return caller.exchange("/api/v1/prices/" + sku + "/" + currency, HttpMethod.PUT, json("{\"unitPrice\":\"" + unitPrice + "\"}", null), String.class);
    }

    private ResponseEntity<String> place(String key, String items, String amount, String currency) {
        String shown = amount == null ? "" : "\"amount\":\"" + amount + "\",";
        return customer.postForEntity("/api/v1/orders", json("{\"items\":[" + items + "]," + shown + "\"currency\":\"" + currency + "\"}", key), String.class);
    }

    private static HttpEntity<String> json(String body, String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        return new HttpEntity<>(body, headers);
    }

    private static String items(String sku, int quantity) {
        return "{\"sku\":\"" + sku + "\",\"quantity\":" + quantity + "}";
    }

    private static String items(String sku, int quantity, String other, int otherQuantity) {
        return items(sku, quantity) + "," + items(other, otherQuantity);
    }

    private static String key() {
        return "order-" + UUID.randomUUID();
    }
}
