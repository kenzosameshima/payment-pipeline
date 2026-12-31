package com.example.provider;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderSimulatorTest {

    private final ProviderSimulator simulator = ProviderSimulator.start(0);
    private final HttpClient http = HttpClient.newHttpClient();
    private final String paymentId = UUID.randomUUID().toString();

    @AfterEach
    void stop() {
        simulator.close();
        http.close();
    }

    @Test
    void authorizesAndCapturesOnce() throws Exception {
        assertThat(result(authorize("a", "10.00"))).isEqualTo("APPROVED");
        assertThat(result(post("captures", "c"))).isEqualTo("APPROVED");

        assertThat(result(post("captures", "another key"))).isEqualTo("REFUSED");
        assertThat(result(post("voids", "v"))).as("captured money cannot be voided").isEqualTo("REFUSED");
        assertThat(held("captures")).isEqualTo(1);
    }

    @Test
    void repeatsItsAnswerForAKeyItKnows() throws Exception {
        String first = authorize("a", "10.00").body();

        assertThat(authorize("a", "10.00").body()).isEqualTo(first);
        assertThat(authorize("a", "11.00").statusCode()).as("the same key for something else").isEqualTo(422);
        assertThat(held("authorizations")).isEqualTo(1);
    }

    @Test
    void refusesTheAmountThatStandsForADeclinedCard() throws Exception {
        assertThat(result(authorize("a", "402.0000"))).isEqualTo("REFUSED");
    }

    @Test
    void aLostResponseHidesARequestThatWasCarriedOut() throws Exception {
        simulator.failNext(Fault.LOSE_RESPONSE);

        assertThatThrownBy(() -> authorize("a", "10.00")).isInstanceOf(IOException.class);

        assertThat(held("authorizations")).isEqualTo(1);
        assertThat(result(authorize("a", "10.00"))).as("asking again with the key finds out").isEqualTo("APPROVED");
        assertThat(held("authorizations")).isEqualTo(1);
    }

    @Test
    void refundsACapturedPaymentOnce() throws Exception {
        authorize("a", "10.00");
        post("captures", "c");

        assertThat(result(post("refunds", "r"))).isEqualTo("APPROVED");

        assertThat(result(post("refunds", "r"))).as("the same key").isEqualTo("APPROVED");
        assertThat(result(post("refunds", "another key"))).isEqualTo("REFUSED");
        assertThat(result(post("voids", "v"))).as("refunded money cannot be voided").isEqualTo("REFUSED");
        assertThat(result(post("captures", "c2"))).isEqualTo("REFUSED");
        assertThat(held("refunds")).isEqualTo(1);
        assertThat(held("captures")).as("it was captured all the same").isEqualTo(1);
        assertThat(this.<String>field("status")).isEqualTo("REFUNDED");
    }

    @Test
    void refundsOnlyWhatWasCapturedAndSaysWhy() throws Exception {
        assertThat(reason(post("refunds", "r1"))).isEqualTo("There is no capture to refund: the payment is NONE");
        authorize("a", "10.00");
        assertThat(reason(post("refunds", "r2"))).isEqualTo("There is no capture to refund: the payment is AUTHORIZED");
        post("voids", "v");
        assertThat(reason(post("refunds", "r3"))).isEqualTo("There is no capture to refund: the payment is VOIDED");
        assertThat(held("refunds")).isZero();
    }

    @Test
    void bothFaultsApplyToARefund() throws Exception {
        authorize("a", "10.00");
        post("captures", "c");
        simulator.failNext(Fault.UNAVAILABLE, Fault.LOSE_RESPONSE);

        assertThat(post("refunds", "r").statusCode()).isEqualTo(503);
        assertThat(held("refunds")).as("unavailable").isZero();
        assertThatThrownBy(() -> post("refunds", "r")).isInstanceOf(IOException.class);
        assertThat(held("refunds")).as("done, but the answer was lost").isEqualTo(1);
        assertThat(result(post("refunds", "r"))).isEqualTo("APPROVED");
        assertThat(held("refunds")).isEqualTo(1);
    }

    @Test
    void anUnavailableProviderDoesNothing() throws Exception {
        send("POST", "/simulator/faults", null, "{\"fault\":\"UNAVAILABLE\",\"count\":1}");

        assertThat(authorize("a", "10.00").statusCode()).isEqualTo(503);
        assertThat(send("GET", "/v1/payments/" + paymentId, null, "").statusCode()).isEqualTo(404);
    }

    @Test
    void listsWhatItHoldsInPagesOrderedById() throws Exception {
        for (String id : List.of("c", "a", "d", "b")) {
            send("POST", "/v1/authorizations", "key " + id, "{\"paymentId\":\"" + id + "\",\"amount\":\"10.00\",\"currency\":\"USD\"}");
        }

        assertThat(ids("?limit=3")).containsExactly("a", "b", "c");
        assertThat(ids("?after=c&limit=3")).containsExactly("d");
        assertThat(ids("?after=d&limit=3")).as("the end").isEmpty();
        assertThat(ids("")).as("without a limit").containsExactly("a", "b", "c", "d");
        assertThat(ids("?after=bb")).as("after an id that is not there").containsExactly("c", "d");
    }

    @Test
    void listsTheSameFieldsAsForOnePayment() throws Exception {
        authorize("a", "10.00");
        post("captures", "c");
        post("refunds", "r");

        assertThat(list("").body()).isEqualTo("[" + send("GET", "/v1/payments/" + paymentId, null, "").body() + "]");
    }

    @Test
    void refusesALimitThatIsOutOfRange() throws Exception {
        for (String limit : List.of("0", "-1", "501", "many")) {
            assertThat(list("?limit=" + limit).statusCode()).as(limit).isEqualTo(400);
        }
        assertThat(list("?limit=500").statusCode()).isEqualTo(200);
    }

    // ---- who may ask -------------------------------------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({"GET,/v1/payments", "GET,/v1/payments/P1", "POST,/v1/authorizations", "POST,/v1/captures", "POST,/v1/voids",
            "POST,/v1/refunds", "POST,/simulator/faults", "GET,/simulator/faults", "GET,/v1", "GET,/health/../v1/payments", "GET,/%76%31/payments"})
    void nothingButItsHealthIsAnsweredWithoutTheKey(String method, String path) throws Exception {
        try (ProviderSimulator guarded = ProviderSimulator.start(0, "the-key", true)) {
            for (String authorization : new String[]{null, "", "Bearer", "Bearer ", "Bearer the-ke", "Bearer the-key2", "Bearer THE-KEY", "Basic the-key", "the-key"}) {
                HttpResponse<String> response = send(guarded, authorization, method, path, "k", "{\"fault\":\"UNAVAILABLE\"}");

                assertThat(response.statusCode()).as("%s", authorization).isEqualTo(401);
                assertThat(response.headers().firstValue("WWW-Authenticate")).as("%s", authorization).contains("Bearer");
                assertThat(response.body()).doesNotContain("the-key");
            }
            assertThat(send(guarded, null, "GET", "/health", null, "").statusCode()).isEqualTo(200);
        }
    }

    @Test
    void theKeyOpensEverything() throws Exception {
        try (ProviderSimulator guarded = ProviderSimulator.start(0, "the-key", true)) {
            assertThat(send(guarded, "Bearer the-key", "POST", "/v1/authorizations", "a", authorization("10.00", "USD")).statusCode()).isEqualTo(200);
            assertThat(send(guarded, "Bearer the-key", "GET", "/v1/payments/" + paymentId, null, "").statusCode()).isEqualTo(200);
            assertThat(send(guarded, "bearer the-key", "POST", "/simulator/faults", null, "{\"fault\":\"UNAVAILABLE\"}").statusCode()).isEqualTo(200);
        }
    }

    @Test
    void doesNotStartWithAKeyThatProtectsNothing() {
        for (String key : List.of("", " ", "a key", "key\n")) {
            assertThatThrownBy(() -> ProviderSimulator.start(0, key, false).close()).as("'%s'", key).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void theProgramNeedsAKeyAndLeavesFaultsOffUnlessToldOtherwise() throws Exception {
        assertThatThrownBy(() -> ProviderSimulatorApplication.start(Map.of("PORT", "0")).close())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("PROVIDER_API_KEY");
        assertThatThrownBy(() -> ProviderSimulatorApplication.start(Map.of("PORT", "0", "PROVIDER_API_KEY", " ")).close())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("PROVIDER_API_KEY");

        assertThat(faultsOfTheProgram(Map.of())).isEqualTo(404);
        assertThat(faultsOfTheProgram(Map.of("SIMULATOR_FAULTS_ENABLED", "yes"))).isEqualTo(404);
        assertThat(faultsOfTheProgram(Map.of("SIMULATOR_FAULTS_ENABLED", "true"))).isEqualTo(200);
    }

    private int faultsOfTheProgram(Map<String, String> more) throws Exception {
        Map<String, String> environment = new HashMap<>(Map.of("PORT", "0", "PROVIDER_API_KEY", "the-key"));
        environment.putAll(more);
        try (ProviderSimulator program = ProviderSimulatorApplication.start(environment)) {
            assertThat(send(program, null, "POST", "/simulator/faults", null, "{\"fault\":\"UNAVAILABLE\"}").statusCode()).isEqualTo(401);
            return send(program, "Bearer the-key", "POST", "/simulator/faults", null, "{\"fault\":\"UNAVAILABLE\"}").statusCode();
        }
    }

    // ---- what it does not take ---------------------------------------------------------------------------------------

    @Test
    void faultsThatAreTurnedOffHappenToNobody() throws Exception {
        try (ProviderSimulator faultless = ProviderSimulator.start(0, null, false)) {
            assertThat(send(faultless, null, "POST", "/simulator/faults", null, "{\"fault\":\"UNAVAILABLE\"}").statusCode()).isEqualTo(404);
            assertThat(send(faultless, null, "POST", "/v1/authorizations", "a", authorization("10.00", "USD")).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void aBodyOfMoreThan64KiBIsNotRead() throws Exception {
        String request = "{\"fault\":\"UNAVAILABLE\"}";

        assertThat(send("POST", "/simulator/faults", null, request + " ".repeat(65536 - request.length())).statusCode()).isEqualTo(200);
        assertThat(send("POST", "/simulator/faults", null, request + " ".repeat(65537 - request.length())).statusCode()).isEqualTo(413);
        assertThat(authorize("a", "10.00").statusCode()).as("only the first request added a fault").isEqualTo(503);
        assertThat(authorize("a", "10.00").statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2147483647", "2147483648", "1001", "0", "-1", "1.5", "\"2\"", "null", "1e10000000"})
    void aNumberOfFaultsThatIsOutOfRangeAddsNone(String count) throws Exception {
        assertThat(send("POST", "/simulator/faults", null, "{\"fault\":\"UNAVAILABLE\",\"count\":" + count + "}").statusCode()).isEqualTo(400);

        assertThat(authorize("a", "10.00").statusCode()).isEqualTo(200);
    }

    @Test
    void faultsDoNotPileUpWithoutEnd() throws Exception {
        String thousand = "{\"fault\":\"UNAVAILABLE\",\"count\":1000}";
        for (int i = 0; i < 10; i++) {
            assertThat(send("POST", "/simulator/faults", null, thousand).statusCode()).isEqualTo(200);
        }

        assertThat(send("POST", "/simulator/faults", null, thousand).statusCode()).isEqualTo(400);
        assertThat(send("POST", "/simulator/faults", null, "{\"fault\":\"UNAVAILABLE\"}").statusCode()).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "ten", "0", "0.0000", "-1", "+1", "1e10000000", "1E-10000000", "1e2", "1.00001", "1234567890123456", ".5", "5.", "NaN", "\u0661"})
    void anAmountThatIsNotMoneyIsNotHeld(String amount) throws Exception {
        assertThat(authorize("a", amount).statusCode()).isEqualTo(400);

        assertThat(send("GET", "/v1/payments/" + paymentId, null, "").statusCode()).as("it leaves no trace").isEqualTo(404);
    }

    @Test
    void theLargestAndTheSmallestAmountAreHeldAsTheyAre() throws Exception {
        assertThat(result(authorize("a", "999999999999999.9999"))).isEqualTo("APPROVED");
        assertThat(this.<String>field("amount")).isEqualTo("999999999999999.9999");
        assertThat(result(send("POST", "/v1/authorizations", "b", "{\"paymentId\":\"small\",\"amount\":\"0.0001\",\"currency\":\"USD\"}"))).isEqualTo("APPROVED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "usd", "US", "USDD", "U$D", "USD\\n"})
    void aCurrencyThatIsNotACodeIsRefused(String currency) throws Exception {
        assertThat(send("POST", "/v1/authorizations", "a", authorization("10.00", currency)).statusCode()).isEqualTo(400);
    }

    @Test
    void aPaymentIdThatIsNotOneIsRefused() throws Exception {
        for (String id : List.of("", " ", "x".repeat(129), "a\\u0000b")) {
            assertThat(send("POST", "/v1/voids", "k", "{\"paymentId\":\"" + id + "\"}").statusCode()).as(id).isEqualTo(400);
        }
        assertThat(ids("")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"%00", "%0d%0aX-Forged:%201", "..%2f..%2fhealth", "%ff%fe", "a/b"})
    void anIdItCannotHaveIsJustNotFound(String id) throws Exception {
        HttpResponse<String> response = send("GET", "/v1/payments/" + id, null, "");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("X-Forged")).isEmpty();
    }

    @Test
    void anIdempotencyKeyHasAtMost128PrintableCharacters() throws Exception {
        assertThat(authorize("x".repeat(128), "10.00").statusCode()).isEqualTo(200);
        assertThat(authorize("x".repeat(129), "10.00").statusCode()).isEqualTo(400);
        assertThat(authorize(" ", "10.00").statusCode()).isEqualTo(400);
        assertThat(authorize(null, "10.00").statusCode()).isEqualTo(400);
        // The HTTP client refuses to send these, so they are written by hand.
        assertThat(statusOfRawRequestWithKey("a\u0001b")).isEqualTo("HTTP/1.1 400 Bad Request");
        assertThat(statusOfRawRequestWithKey("a\u007fb")).isEqualTo("HTTP/1.1 400 Bad Request");
        assertThat(statusOfRawRequestWithKey("ab")).isEqualTo("HTTP/1.1 200 OK");
    }

    private String statusOfRawRequestWithKey(String key) throws IOException {
        String body = "{\"paymentId\":\"raw\"}";
        try (Socket socket = new Socket("localhost", URI.create(simulator.url()).getPort())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("POST /v1/voids HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nIdempotency-Key: " + key
                    + "\r\nContent-Length: " + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.ISO_8859_1));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines().findFirst().orElse("");
        }
    }

    // ---- asking ------------------------------------------------------------------------------------------------------

    private String authorization(String amount, String currency) {
        return "{\"paymentId\":\"" + paymentId + "\",\"amount\":\"" + amount + "\",\"currency\":\"" + currency + "\"}";
    }

    private HttpResponse<String> list(String query) throws Exception {
        return send("GET", "/v1/payments" + query, null, "");
    }

    private List<String> ids(String query) throws Exception {
        return JsonPath.read(list(query).body(), "$[*].paymentId");
    }

    private HttpResponse<String> authorize(String key, String amount) throws Exception {
        return send("POST", "/v1/authorizations", key, authorization(amount, "USD"));
    }

    private HttpResponse<String> post(String what, String key) throws Exception {
        return send("POST", "/v1/" + what, key, "{\"paymentId\":\"" + paymentId + "\"}");
    }

    private int held(String field) throws Exception {
        return this.<Integer>field(field);
    }

    private <T> T field(String field) throws Exception {
        return JsonPath.read(send("GET", "/v1/payments/" + paymentId, null, "").body(), "$." + field);
    }

    private static String result(HttpResponse<String> response) {
        return JsonPath.read(response.body(), "$.result");
    }

    private static String reason(HttpResponse<String> response) {
        assertThat(result(response)).isEqualTo("REFUSED");
        return JsonPath.read(response.body(), "$.reason");
    }

    private HttpResponse<String> send(String method, String path, String key, String body) throws Exception {
        return send(simulator, null, method, path, key, body);
    }

    private HttpResponse<String> send(ProviderSimulator to, String authorization, String method, String path, String key, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(to.url() + path))
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
