package com.example.provider;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
    void anUnavailableProviderDoesNothing() throws Exception {
        send("POST", "/simulator/faults", null, "{\"fault\":\"UNAVAILABLE\",\"count\":1}");

        assertThat(authorize("a", "10.00").statusCode()).isEqualTo(503);
        assertThat(send("GET", "/v1/payments/" + paymentId, null, "").statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> authorize(String key, String amount) throws Exception {
        return send("POST", "/v1/authorizations", key,
                "{\"paymentId\":\"" + paymentId + "\",\"amount\":\"" + amount + "\",\"currency\":\"USD\"}");
    }

    private HttpResponse<String> post(String what, String key) throws Exception {
        return send("POST", "/v1/" + what, key, "{\"paymentId\":\"" + paymentId + "\"}");
    }

    private int held(String field) throws Exception {
        return JsonPath.read(send("GET", "/v1/payments/" + paymentId, null, "").body(), "$." + field);
    }

    private static String result(HttpResponse<String> response) {
        return JsonPath.read(response.body(), "$.result");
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
