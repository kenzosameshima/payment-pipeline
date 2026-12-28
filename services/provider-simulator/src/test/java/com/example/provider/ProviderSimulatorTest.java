package com.example.provider;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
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

    private HttpResponse<String> list(String query) throws Exception {
        return send("GET", "/v1/payments" + query, null, "");
    }

    private List<String> ids(String query) throws Exception {
        return JsonPath.read(list(query).body(), "$[*].paymentId");
    }

    private HttpResponse<String> authorize(String key, String amount) throws Exception {
        return send("POST", "/v1/authorizations", key,
                "{\"paymentId\":\"" + paymentId + "\",\"amount\":\"" + amount + "\",\"currency\":\"USD\"}");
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
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(simulator.url() + path))
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
