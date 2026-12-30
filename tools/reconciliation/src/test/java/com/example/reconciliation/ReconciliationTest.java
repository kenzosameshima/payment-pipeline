package com.example.reconciliation;

import com.example.provider.ProviderSimulator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static com.example.reconciliation.FakeSources.BALANCES;
import static com.example.reconciliation.FakeSources.ENTRIES;
import static com.example.reconciliation.FakeSources.ORDERS;
import static com.example.reconciliation.FakeSources.PAYMENTS;
import static com.example.reconciliation.FakeSources.PROVIDER;
import static com.example.reconciliation.FakeSources.TOKEN;
import static org.assertj.core.api.Assertions.assertThat;

/** The whole program, from its settings to its exit code, against sources it reads over real HTTP. */
class ReconciliationTest {

    private static final String LONG_AGO = "2026-01-01T00:00:00.123456Z";
    private static final String PROVIDER_KEY = "key-of-the-provider";

    private final FakeSources sources = new FakeSources();
    private final Map<String, String> environment = new HashMap<>();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @BeforeEach
    void configure() {
        environment.put("RECONCILIATION_ORDERS_URL", sources.url());
        environment.put("RECONCILIATION_PAYMENTS_URL", sources.url());
        environment.put("RECONCILIATION_LEDGER_URL", sources.url() + "/");
        environment.put("RECONCILIATION_PROVIDER_URL", sources.url());
        environment.put("RECONCILIATION_TOKEN", TOKEN);
    }

    @AfterEach
    void stop() {
        sources.close();
        assertThat(output() + errors()).as("the token is never printed").doesNotContain(TOKEN).doesNotContain("signature")
                .as("nor is the provider's key").doesNotContain(PROVIDER_KEY);
    }

    // ---- exit codes --------------------------------------------------------------------------------------------------

    @Test
    void agreementIsZero() {
        for (int i = 1; i <= 5; i++) {
            settledOrder(i, LONG_AGO);
        }
        sources.put(BALANCES, "USD", balance("50.0000", 5, "50.0000", 5));

        assertThat(run()).isEqualTo(0);

        assertThat(output()).isEqualToNormalizingNewlines("""
                Compared 5 orders, 5 payments, 5 ledger entries, 1 balances and 5 payments at the provider: \
                0 disagreements, 0 in flight, 0 orders need a person.
                """);
        assertThat(errors()).isEmpty();
    }

    @Test
    void aDisagreementIsOne() {
        settledOrder(1, LONG_AGO);
        sources.put(PAYMENTS, "P2", payment("P2", null, "SETTLED", LONG_AGO)).put(PROVIDER, "P2", held("P2", "CAPTURED", 1));

        assertThat(run()).isEqualTo(1);

        assertThat(output())
                .contains("DISAGREEMENT SETTLED_NOT_IN_LEDGER payment=P2: The payment is SETTLED, but the ledger has no entry for it.")
                .contains("1 disagreements, 0 in flight, 0 orders need a person.");
    }

    @Test
    void whatIsInFlightOrNeedsAPersonIsPrintedAndStillZero() {
        sources.put(ORDERS, "O1", order("O1", "CONFIRMED", "P1", Instant.now().toString()));
        sources.put(ORDERS, "O2", order("O2", "NEEDS_ATTENTION", null, LONG_AGO));

        assertThat(run()).isEqualTo(0);

        assertThat(output())
                .contains("IN_FLIGHT ORDER_CONFIRMED_NOT_SETTLED order=O1 payment=P1: ")
                .contains("NEEDS_ATTENTION ORDER_NEEDS_ATTENTION order=O2: ")
                .contains("0 disagreements, 1 in flight, 1 orders need a person.");
    }

    @Test
    void theGracePeriodCanBeSet() {
        sources.put(ORDERS, "O1", order("O1", "CONFIRMED", "P1", Instant.now().minusSeconds(60).toString()));

        assertThat(run()).as("5 minutes by default").isEqualTo(0);
        environment.put("RECONCILIATION_GRACE_PERIOD", "PT30S");
        assertThat(run()).isEqualTo(1);
    }

    // ---- a run that is not complete ----------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {ORDERS, PAYMENTS, ENTRIES, BALANCES, PROVIDER})
    void aSourceThatDoesNotAnswerProperlyIsTwo(String path) {
        settledOrder(1, LONG_AGO);

        String[][] answers = {
                {"401", "{}"}, {"403", "{}"}, {"404", "{}"}, {"500", "[]"}, {"503", ""}, {"302", ""}, {"204", ""},
                {"200", ""}, {"200", "not json"}, {"200", "{}"}, {"200", "null"}, {"200", "[1]"}, {"200", "[{}]"}, {"200", "[] []"}, {"200", "["}};
        for (String[] answer : answers) {
            sources.answer(path, Integer.parseInt(answer[0]), answer[1]);

            assertThat(run()).as(answer[0] + " " + answer[1]).isEqualTo(2);
            assertThat(errors()).contains("Could not run: ").contains(path);
            assertThat(output()).as("nothing that looks like a result").isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ORDERS", "PAYMENTS", "LEDGER", "PROVIDER"})
    void aSourceThatCannotBeReachedIsTwo(String source) {
        FakeSources gone = new FakeSources();
        gone.close();
        environment.put("RECONCILIATION_" + source + "_URL", gone.url());

        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains("Could not run: ").contains(gone.url());
    }

    @Test
    void aTokenThatIsRefusedIsTwo() {
        environment.put("RECONCILIATION_TOKEN", "somebody-elses");

        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains("401").doesNotContain("somebody-elses");
    }

    /** A value nobody understands must not be skipped over, nor guessed at. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"SETTLED\"     | \"PARTLY_REFUNDED\"",
            "\"SETTLED\"     | null",
            "\"10.0000\"     | \"ten\"",
            "\"10.0000\"     | 10.0",
            "\"10.0000\"     | null",
            "\"USD\"         | \"\"",
            "\"2026-01-01T00:00:00.123456Z\" | \"yesterday\"",
            "\"2026-01-01T00:00:00.123456Z\" | 1767225600",
            "\"id\"          | \"key\"",
            "\"orderId\"     | \"order\""})
    void aMalformedRecordIsTwo(String field, String broken) {
        String payment = payment("P1", "O1", "SETTLED", LONG_AGO);
        assertThat(payment).contains(field);
        sources.put(PAYMENTS, "P1", payment.replace(field, broken));

        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains(PAYMENTS);
    }

    /** A ledger that does not say what was given back must not be read as having given back nothing. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"refundedAmount\" | \"refunded\"",
            "\"0.0000\"         | null",
            "\"0.0000\"         | 0",
            "\"0.0000\"         | \"nothing\""})
    void aLedgerEntryWithoutWhatWasRefundedIsTwo(String field, String broken) {
        String entry = entry("P1", LONG_AGO);
        assertThat(entry).contains(field);
        sources.put(ENTRIES, "P1", entry.replace(field, broken));

        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains(ENTRIES).contains("refundedAmount");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"refunds\":0         | \"refunded\":0",
            "\"refunds\":0         | \"refunds\":null",
            "\"refunds\":0         | \"refunds\":\"0\"",
            "\"refunds\":0         | \"refunds\":0.5",
            "\"amount\":\"10.00\"  | \"amount\":null"})
    void aRefundTheProviderDoesNotDescribeIsTwo(String field, String broken) {
        String held = held("P1", "REFUNDED", 1);
        assertThat(held).contains(field);
        sources.put(PROVIDER, "P1", held.replace(field, broken));

        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains(PROVIDER).contains(field.substring(1, field.indexOf('"', 1)));
    }

    @Test
    void aSourceThatRepeatsItselfDoesNotKeepItBusyForEver() {
        sources.answer(PAYMENTS, 200, "[" + payment("P1", null, "CREATED", LONG_AGO) + "]");

        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains("P1").contains("twice");
    }

    @Test
    void twoPaymentsForOneOrderCannotBeCompared() {
        sources.put(PAYMENTS, "P1", payment("P1", "O1", "VOIDED", LONG_AGO)).put(PAYMENTS, "P2", payment("P2", "O1", "SETTLED", LONG_AGO));

        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains("Payments P1 and P2 are both for order O1");
    }

    // ---- settings ----------------------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"ORDERS_URL", "PAYMENTS_URL", "LEDGER_URL", "PROVIDER_URL", "TOKEN"})
    void aMissingSettingIsTwo(String name) {
        environment.remove("RECONCILIATION_" + name);
        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains("RECONCILIATION_" + name);

        environment.put("RECONCILIATION_" + name, " ");
        assertThat(run()).isEqualTo(2);
    }

    @ParameterizedTest
    @CsvSource({"ORDERS_URL,localhost:8083", "ORDERS_URL,ftp://localhost", "ORDERS_URL,http://user:secret@localhost", "ORDERS_URL,http://a b",
            "GRACE_PERIOD,5 minutes", "GRACE_PERIOD,-PT5M"})
    void aSettingThatIsNotValidIsTwo(String name, String value) {
        environment.put("RECONCILIATION_" + name, value);

        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains("RECONCILIATION_" + name).doesNotContain("secret");
    }

    /** The HTTP client's own complaint about such a header would quote it. */
    @Test
    void aTokenThatCannotBeSentIsNotPrintedEither() {
        environment.put("RECONCILIATION_TOKEN", "sec\nret");

        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains("RECONCILIATION_TOKEN").doesNotContain("sec\nret").doesNotContain("Bearer");
    }

    @Test
    void whitespaceAroundTheTokenIsForgiven() {
        environment.put("RECONCILIATION_TOKEN", TOKEN + "\r\n");

        assertThat(run()).isEqualTo(0);
    }

    // ---- how it reads ------------------------------------------------------------------------------------------------

    @Test
    void theTokenIsNotGivenToTheProvider() {
        run();

        assertThat(sources.tokensSeenByTheProvider).isNotEmpty().containsOnly("null");
    }

    @Test
    void theProvidersKeyIsGivenToTheProviderOnly() {
        environment.put("RECONCILIATION_PROVIDER_API_KEY", PROVIDER_KEY);
        settledOrder(1, LONG_AGO);
        sources.put(BALANCES, "USD", balance("10.0000", 1, "10.0000", 1));

        assertThat(run()).as("the services accept only the token").isEqualTo(0);

        assertThat(sources.tokensSeenByTheProvider).isNotEmpty().containsOnly("Bearer " + PROVIDER_KEY);
    }

    @Test
    void anEmptyKeyIsNotSent() {
        environment.put("RECONCILIATION_PROVIDER_API_KEY", " ");

        assertThat(run()).isEqualTo(0);
        assertThat(sources.tokensSeenByTheProvider).isNotEmpty().containsOnly("null");
    }

    @Test
    void aKeyThatCannotBeSentIsTwoAndNotPrinted() {
        environment.put("RECONCILIATION_PROVIDER_API_KEY", PROVIDER_KEY + "\nmore");

        assertThat(run()).isEqualTo(2);
        assertThat(errors()).contains("RECONCILIATION_PROVIDER_API_KEY");
        assertThat(sources.requests).isEmpty();
    }

    @Test
    void aProviderThatRefusesTheKeyIsTwoAndSaysThatItIsTheKey() {
        try (ProviderSimulator simulator = ProviderSimulator.start(0, "another-key", false)) {
            environment.put("RECONCILIATION_PROVIDER_URL", simulator.url());
            for (String key : new String[]{"", PROVIDER_KEY}) {
                environment.put("RECONCILIATION_PROVIDER_API_KEY", key);

                assertThat(run()).isEqualTo(2);
                assertThat(errors()).contains("401").contains("RECONCILIATION_PROVIDER_API_KEY");
            }
        }
    }

    /** What the provider holds has no timestamp, so whatever happens after it was read has to show in the payments. */
    @Test
    void theProviderIsReadToTheEndBeforeThePayments() {
        settledOrder(1, LONG_AGO);

        run();

        assertThat(sources.requests.lastIndexOf(PROVIDER)).isLessThan(sources.requests.indexOf(PAYMENTS));
    }

    /** Databases and languages order UUIDs differently, so the order is the source's business. */
    @Test
    void pagesFollowTheSourcesOwnOrder() {
        for (String id : new String[]{"f", "0", "a&b=c d", "9", "b"}) {
            sources.put(PAYMENTS, id, payment(id, null, "CREATED", LONG_AGO));
        }

        assertThat(run()).isEqualTo(0);
        assertThat(output()).contains("5 payments,");
    }

    @Test
    void whatASourceSaysCannotForgeALineOfTheReport() {
        sources.put(PROVIDER, "X\nDISAGREEMENT FORGED\u001b[2J", held("X", "CAPTURED", 1).replace("\"X\"", "\"X\\nDISAGREEMENT FORGED\\u001b[2J\""));

        assertThat(run()).isEqualTo(1);
        assertThat(output().lines()).hasSize(2);
        assertThat(output()).doesNotContain("\u001b");
    }

    @Test
    void readsTheProviderSimulatorItself() throws Exception {
        try (ProviderSimulator simulator = ProviderSimulator.start(0, PROVIDER_KEY, false); HttpClient http = HttpClient.newHttpClient()) {
            environment.put("RECONCILIATION_PROVIDER_URL", simulator.url());
            environment.put("RECONCILIATION_PROVIDER_API_KEY", PROVIDER_KEY);
            post(http, simulator, "authorizations", "{\"paymentId\":\"P1\",\"amount\":\"10.00\",\"currency\":\"USD\"}");
            post(http, simulator, "captures", "{\"paymentId\":\"P1\"}");
            post(http, simulator, "authorizations", "{\"paymentId\":\"P2\",\"amount\":\"402\",\"currency\":\"USD\"}");
            post(http, simulator, "authorizations", "{\"paymentId\":\"P3\",\"amount\":\"10.00\",\"currency\":\"USD\"}");
            sources.put(ORDERS, "O1", order("O1", "CONFIRMED", "P1", LONG_AGO)).put(ENTRIES, "P1", entry("P1", LONG_AGO))
                    .put(PAYMENTS, "P1", payment("P1", "O1", "SETTLED", LONG_AGO))
                    .put(PAYMENTS, "P2", payment("P2", null, "DECLINED", LONG_AGO))
                    .put(PAYMENTS, "P3", payment("P3", null, "VOIDED", LONG_AGO));

            assertThat(run()).isEqualTo(1);
            assertThat(output()).contains("DISAGREEMENT STILL_HELD_AT_PROVIDER payment=P3: ").contains("3 payments at the provider: 1 disagreements");
        }
    }

    private static void post(HttpClient http, ProviderSimulator simulator, String what, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(simulator.url() + "/v1/" + what))
                .header("Authorization", "Bearer " + PROVIDER_KEY)
                .header("Idempotency-Key", (what + body).replaceAll("[^A-Za-z0-9]", "")).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        assertThat(http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
    }

    // ---- records, as the services write them -------------------------------------------------------------------------

    private void settledOrder(int number, String at) {
        String order = "O" + number;
        String payment = "P" + number;
        sources.put(ORDERS, order, order(order, "CONFIRMED", payment, at)).put(PAYMENTS, payment, payment(payment, order, "SETTLED", at))
                .put(ENTRIES, payment, entry(payment, at)).put(PROVIDER, payment, held(payment, "CAPTURED", 1));
    }

    private static String order(String id, String status, String paymentId, String updatedAt) {
        return "{\"id\":\"" + id + "\",\"status\":\"" + status + "\",\"paymentId\":" + quoted(paymentId)
                + ",\"amount\":\"10.0000\",\"currency\":\"USD\",\"updatedAt\":\"" + updatedAt + "\"}";
    }

    private static String payment(String id, String orderId, String status, String updatedAt) {
        return "{\"id\":\"" + id + "\",\"orderId\":" + quoted(orderId) + ",\"status\":\"" + status
                + "\",\"amount\":\"10.0000\",\"currency\":\"USD\",\"updatedAt\":\"" + updatedAt + "\"}";
    }

    private static String entry(String paymentId, String recordedAt) {
        return "{\"paymentId\":\"" + paymentId + "\",\"amount\":\"10.0000\",\"currency\":\"USD\",\"refundedAmount\":\"0.0000\",\"recordedAt\":\"" + recordedAt + "\"}";
    }

    private static String balance(String total, long entries, String entriesTotal, long entriesCount) {
        return "{\"currency\":\"USD\",\"total\":\"" + total + "\",\"entries\":" + entries
                + ",\"entriesTotal\":\"" + entriesTotal + "\",\"entriesCount\":" + entriesCount + "}";
    }

    private static String held(String paymentId, String status, int captures) {
        return "{\"paymentId\":\"" + paymentId + "\",\"status\":\"" + status
                + "\",\"amount\":\"10.00\",\"currency\":\"USD\",\"authorizations\":1,\"captures\":" + captures + ",\"refunds\":0,\"voids\":0}";
    }

    private static String quoted(String text) {
        return text == null ? "null" : "\"" + text + "\"";
    }

    // ---- running it --------------------------------------------------------------------------------------------------

    private int run() {
        out.reset();
        err.reset();
        return Reconciliation.run(environment, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String errors() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
