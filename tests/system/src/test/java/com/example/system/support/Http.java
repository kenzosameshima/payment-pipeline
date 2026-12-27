package com.example.system.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Plain HTTP requests, the way a caller outside the system makes them. */
final class Http {

    static final ObjectMapper JSON = new ObjectMapper();

    // HTTP/1.1: the provider simulator does not know the upgrade the client would otherwise offer.
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    record Response(int status, String body) {

        JsonNode json() {
            try {
                return JSON.readTree(body);
            } catch (IOException ex) {
                throw new UncheckedIOException("Not JSON: " + body, ex);
            }
        }

        Response expect(int expected) {
            if (status != expected) {
                throw new AssertionError("Expected status " + expected + " but got " + status + ": " + body);
            }
            return this;
        }
    }

    private Http() {
    }

    /** @param token null to send none */
    static Response get(String url, String token) {
        return send(request(url, token).GET());
    }

    static Response send(String method, String url, String token, Object body, Map<String, String> headers) {
        try {
            HttpRequest.Builder request = request(url, token)
                    .header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
            headers.forEach(request::header);
            return send(request);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static HttpRequest.Builder request(String url, String token) {
        // Longer than it takes to read the metrics of a service whose database is down.
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20));
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }

    private static Response send(HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
