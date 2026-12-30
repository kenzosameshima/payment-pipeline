package com.example.ledger.api;

import com.example.ledger.ledger.LedgerService;
import com.example.ledger.support.Events;
import com.example.ledger.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;

/** What reconciliation and auditors read from the ledger, over real HTTP and against a real PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.kafka.listener.auto-startup=false")
@Import(PostgresTestConfig.class)
class LedgerExportTest {

    private static final String ENTRIES = "/api/v1/ledger/entries";
    private static final String CHECK = "/api/v1/ledger/balances/check";
    private static final String ACCOUNTS = "/api/v1/ledger/accounts";

    @Autowired
    private TestRestTemplate anonymous;

    @Autowired
    private LedgerService ledger;

    @Autowired
    private JdbcTemplate jdbc;

    private TestRestTemplate auditor;

    /** The journal refuses to be emptied, so this does what only the owner of its tables can. */
    @BeforeEach
    void emptyLedger() {
        jdbc.execute("""
                ALTER TABLE journal_entries DISABLE TRIGGER USER;
                ALTER TABLE journal_postings DISABLE TRIGGER USER;
                TRUNCATE journal_entries, journal_postings, balances;
                ALTER TABLE journal_entries ENABLE TRIGGER USER;
                ALTER TABLE journal_postings ENABLE TRIGGER USER""");
        auditor = as(anonymous, "auditor", "ledger:read");
    }

    @Test
    void allNeedTheScopeToReadTheLedger() {
        for (String path : List.of(ENTRIES, CHECK, ACCOUNTS)) {
            assertThat(status(anonymous, path)).as(path).isEqualTo(401);
            assertThat(status(as(anonymous, "alice", "orders:operate", "payments:operate"), path)).as(path).isEqualTo(403);
            assertThat(status(auditor, path)).as(path).isEqualTo(200);
        }
    }

    @Test
    void showsAnEntry() {
        UUID paymentId = settle("125.5", "USD");

        Map<String, Object> entry = read(ENTRIES).getFirst();

        assertThat(entry).containsOnlyKeys("paymentId", "amount", "currency", "refundedAmount", "recordedAt")
                .containsEntry("paymentId", paymentId.toString())
                .containsEntry("amount", "125.5000")
                .containsEntry("currency", "USD");
        assertThat(OffsetDateTime.parse((String) entry.get("recordedAt")))
                .isEqualTo(jdbc.queryForObject("SELECT recorded_at FROM journal_entries", OffsetDateTime.class));
    }

    @Test
    void pagesThroughAllEntriesOrderedByPayment() {
        for (int i = 0; i < 5; i++) {
            settle("10", "USD");
        }
        List<String> expected = jdbc.queryForList("SELECT payment_id::text FROM journal_entries ORDER BY payment_id", String.class);

        List<String> read = new ArrayList<>();
        List<Map<String, Object>> page = read(ENTRIES + "?limit=2");
        while (!page.isEmpty()) {
            assertThat(page).hasSizeLessThanOrEqualTo(2);
            page.forEach(entry -> read.add((String) entry.get("paymentId")));
            page = read(ENTRIES + "?limit=2&after=" + read.getLast());
        }

        assertThat(read).isEqualTo(expected);
        assertThat(read(ENTRIES)).as("without a limit").hasSize(5);
    }

    @Test
    void refusesParametersThatAreNotValid() {
        for (String query : List.of("?limit=0", "?limit=-1", "?limit=501", "?limit=many", "?after=not-an-id")) {
            ResponseEntity<String> response = auditor.getForEntity(ENTRIES + query, String.class);

            assertThat(response.getStatusCode().value()).as(query).isEqualTo(400);
            assertThat(response.getHeaders().getContentType()).as(query).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
            assertThat(JsonPath.<Map<String, Object>>read(response.getBody(), "$")).as("%s: nothing of the inside is told", query)
                    .containsOnlyKeys("type", "title", "status", "detail", "instance");
            assertThat(response.getBody()).as(query).doesNotContain("java.", "not-an-id", "many");
        }
        assertThat(status(auditor, ENTRIES + "?limit=500")).isEqualTo(200);
    }

    @Test
    void showsEachBalanceNextToTheSumOfItsEntries() {
        settle("10.25", "USD");
        settle("20", "USD");
        settle("7", "EUR");
        jdbc.update("UPDATE balances SET total = total + 1, entries = entries + 1 WHERE currency = 'EUR'");

        assertThat(read(CHECK)).containsExactly(
                Map.of("currency", "EUR", "total", "8.0000", "entries", 2, "entriesTotal", "7.0000", "entriesCount", 1),
                Map.of("currency", "USD", "total", "30.2500", "entries", 2, "entriesTotal", "30.2500", "entriesCount", 2));
    }

    @Test
    void aBalanceWithoutEntriesAndEntriesWithoutABalanceAreBothShown() {
        settle("5", "USD");
        jdbc.update("UPDATE balances SET currency = 'EUR'");

        assertThat(read(CHECK)).containsExactly(
                Map.of("currency", "EUR", "total", "5.0000", "entries", 1, "entriesTotal", "0", "entriesCount", 0),
                Map.of("currency", "USD", "total", "0", "entries", 0, "entriesTotal", "5.0000", "entriesCount", 1));
    }

    @Test
    void showsTheBalanceOfEveryAccountPerCurrency() {
        settle("10.25", "USD");
        settle("20", "USD");
        settle("7", "EUR");

        assertThat(read(ACCOUNTS)).containsExactly(
                Map.of("currency", "EUR", "account", "PROVIDER_RECEIVABLE", "balance", "7.0000"),
                Map.of("currency", "EUR", "account", "SALES", "balance", "-7.0000"),
                Map.of("currency", "USD", "account", "PROVIDER_RECEIVABLE", "balance", "30.2500"),
                Map.of("currency", "USD", "account", "SALES", "balance", "-30.2500"));
    }

    @Test
    void showsHowMuchOfAPaymentWasGivenBack() {
        UUID kept = settle("10", "USD");
        UUID refunded = settle("30", "USD");
        ledger.handle(Events.refunded(UUID.randomUUID(), refunded, "30", "USD"));

        List<Map<String, Object>> entries = read(ENTRIES);

        assertThat(entries).as("still one row per payment").hasSize(2);
        assertThat(entry(entries, kept)).containsEntry("amount", "10.0000").containsEntry("refundedAmount", "0.0000");
        assertThat(entry(entries, refunded)).containsEntry("amount", "30.0000").containsEntry("refundedAmount", "30.0000");
        assertThat(OffsetDateTime.parse((String) entry(entries, refunded).get("recordedAt"))).as("the latest change")
                .isEqualTo(jdbc.queryForObject("SELECT recorded_at FROM journal_entries WHERE kind = 'REFUND'", OffsetDateTime.class));
        assertThat(read(ACCOUNTS)).containsExactly(
                Map.of("currency", "USD", "account", "PROVIDER_RECEIVABLE", "balance", "10.0000"),
                Map.of("currency", "USD", "account", "REFUNDS", "balance", "30.0000"),
                Map.of("currency", "USD", "account", "SALES", "balance", "-40.0000"));
        assertThat(read(CHECK)).containsExactly(
                Map.of("currency", "USD", "total", "10.0000", "entries", 3, "entriesTotal", "10.0000", "entriesCount", 3));
    }

    /** The settlement is what a row is about. Its absence is for reconciliation to report, not to hide behind a row. */
    @Test
    void aRefundWithoutItsSettlementIsNotASettledPayment() {
        ledger.handle(Events.refunded(UUID.randomUUID(), UUID.randomUUID(), "30", "USD"));

        assertThat(read(ENTRIES)).isEmpty();
    }

    @Test
    void aBalanceAgreesWithItsEntriesWhileSettlementsArrive() throws Exception {
        settle("1", "USD");
        try (ExecutorService settling = Executors.newSingleThreadExecutor()) {
            Future<?> settlements = settling.submit(() -> {
                for (int i = 0; i < 200; i++) {
                    settle("1", "USD");
                }
            });
            do {
                Map<String, Object> usd = read(CHECK).getFirst();
                assertThat(usd.get("entriesTotal")).isEqualTo(usd.get("total"));
                assertThat(usd.get("entriesCount")).isEqualTo(usd.get("entries"));
                assertThat(read(ACCOUNTS).stream().map(account -> new BigDecimal((String) account.get("balance")))
                        .reduce(BigDecimal.ZERO, BigDecimal::add)).as("the sum of all accounts").isZero();
            } while (!settlements.isDone());
            settlements.get();
        }
        assertThat(read(CHECK).getFirst()).containsEntry("entriesCount", 201);
    }

    private static Map<String, Object> entry(List<Map<String, Object>> entries, UUID paymentId) {
        return entries.stream().filter(entry -> entry.get("paymentId").equals(paymentId.toString())).findFirst().orElseThrow();
    }

    private UUID settle(String amount, String currency) {
        UUID paymentId = UUID.randomUUID();
        ledger.handle(Events.settled(UUID.randomUUID(), paymentId, amount, currency));
        return paymentId;
    }

    private List<Map<String, Object>> read(String path) {
        ResponseEntity<String> response = auditor.getForEntity(path, String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return JsonPath.read(response.getBody(), "$");
    }

    private static int status(TestRestTemplate http, String path) {
        return http.getForEntity(path, String.class).getStatusCode().value();
    }
}
