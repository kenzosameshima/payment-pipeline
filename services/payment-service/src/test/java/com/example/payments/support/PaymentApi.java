package com.example.payments.support;

import com.jayway.jsonpath.JsonPath;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.Map;

/** Thin HTTP client for the payment endpoints; responses are returned as raw text. */
public class PaymentApi {

    private final TestRestTemplate http;

    public PaymentApi(TestRestTemplate http) {
        this.http = http;
    }

    public ResponseEntity<String> create(String idempotencyKey, String merchantReference) {
        return create(idempotencyKey, merchantReference, "125.5", "USD");
    }

    public ResponseEntity<String> create(String idempotencyKey, String merchantReference, String amount, String currency) {
        return post("/api/v1/payments", idempotencyKey, Map.of(
                "merchantReference", merchantReference,
                "amount", amount,
                "currency", currency));
    }

    public ResponseEntity<String> authorize(String paymentId, String idempotencyKey) {
        return post("/api/v1/payments/" + paymentId + "/authorize", idempotencyKey,
                Map.of("authorizationCode", "AUTH-001"));
    }

    public ResponseEntity<String> settle(String paymentId, String idempotencyKey) {
        return post("/api/v1/payments/" + paymentId + "/settle", idempotencyKey,
                Map.of("settlementReference", "SET-001"));
    }

    public ResponseEntity<String> refund(String paymentId, String idempotencyKey) {
        return refund(paymentId, idempotencyKey, "The customer sent it back");
    }

    public ResponseEntity<String> refund(String paymentId, String idempotencyKey, String reason) {
        return post("/api/v1/payments/" + paymentId + "/refund", idempotencyKey, Map.of("reason", reason));
    }

    public static String paymentIdOf(ResponseEntity<String> response) {
        return JsonPath.read(response.getBody(), "$.paymentId");
    }

    private ResponseEntity<String> post(String path, String idempotencyKey, Map<String, String> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        return http.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }
}
