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
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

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

/** What reconciliation reads from the ledger, over real HTTP and against a real PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.kafka.listener.auto-startup=false")
@Import(PostgresTestConfig.class)
class LedgerExportTest {

    private static final String ENTRIES = "/api/v1/ledger/entries";
    private static final String CHECK = "/api/v1/ledger/balances/check";

    @Autowired
    private TestRestTemplate anonymous;

    @Autowired
    private LedgerService ledger;

    @Autowired
    private JdbcTemplate jdbc;

    private TestRestTemplate auditor;

    @BeforeEach
    void emptyLedger() {
        jdbc.execute("TRUNCATE ledger_entries, balances");
        auditor = as(anonymous, "auditor", "ledger:read");
    }

    @Test
    void bothNeedTheScopeToReadTheLedger() {
        for (String path : List.of(ENTRIES, CHECK)) {
            assertThat(status(anonymous, path)).as(path).isEqualTo(401);
            assertThat(status(as(anonymous, "alice", "orders:operate", "payments:operate"), path)).as(path).isEqualTo(403);
            assertThat(status(auditor, path)).as(path).isEqualTo(200);
        }
    }

    @Test
    void showsAnEntry() {
        UUID paymentId = settle("125.5", "USD");

        Map<String, Object> entry = read(ENTRIES).getFirst();

        assertThat(entry).containsOnlyKeys("paymentId", "amount", "currency", "recordedAt")
                .containsEntry("paymentId", paymentId.toString())
                .containsEntry("amount", "125.5000")
                .containsEntry("currency", "USD");
        assertThat(OffsetDateTime.parse((String) entry.get("recordedAt")))
                .isEqualTo(jdbc.queryForObject("SELECT recorded_at FROM ledger_entries", OffsetDateTime.class));
    }

    @Test
    void pagesThroughAllEntriesOrderedByPayment() {
        for (int i = 0; i < 5; i++) {
            settle("10", "USD");
        }
        List<String> expected = jdbc.queryForList("SELECT payment_id::text FROM ledger_entries ORDER BY payment_id", String.class);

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
            assertThat(status(auditor, ENTRIES + query)).as(query).isEqualTo(400);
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
            } while (!settlements.isDone());
            settlements.get();
        }
        assertThat(read(CHECK).getFirst()).containsEntry("entriesCount", 201);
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
