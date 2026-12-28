package com.example.payments.api;

import com.example.payments.api.error.ApiError;
import com.example.payments.api.error.GlobalExceptionHandler;
import com.example.payments.support.PostgresTestConfig;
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
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A request the client got wrong is answered with a 4xx, whatever way it is wrong, and what the service
 * answers for its own failures says nothing about its internals.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class ApiErrorHandlingTest {

    /** Sends every request with a token that may do everything; who may do what is in PaymentAccessTest. */
    private TestRestTemplate http;

    @Autowired
    void callAsSomebodyWhoMayDoEverything(TestRestTemplate anonymous) {
        http = as(anonymous, "olga", "payments:operate", "metrics:read");
    }

    @Test
    void answersBadRequestForABodyThatIsNotJson() {
        ResponseEntity<String> response = post("/api/v1/payments/" + UUID.randomUUID() + "/settle", "{not json");

        assertThat(response.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void answersBadRequestForAPaymentIdThatIsNotAUuid() {
        ResponseEntity<String> response = post("/api/v1/payments/not-a-uuid/settle", "{\"settlementReference\":\"S-1\"}");

        assertThat(response.getStatusCode().value()).isEqualTo(400);
    }

    /** Access rules are per method, so a method without one is refused before anybody asks whether it exists. */
    @Test
    void answersForbiddenForAVerbTheEndpointDoesNotHave() {
        ResponseEntity<String> response = http.exchange(
                "/api/v1/payments/" + UUID.randomUUID() + "/settle", HttpMethod.GET, null, String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void answersUnsupportedMediaTypeForABodyThatIsNotJson() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.TEXT_PLAIN);
        headers.set("Idempotency-Key", "key-" + UUID.randomUUID());

        ResponseEntity<String> response = http.postForEntity(
                "/api/v1/payments/" + UUID.randomUUID() + "/settle", new HttpEntity<>("hello", headers), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(415);
    }

    @Test
    void doesNotRevealTheMessageOfAnUnexpectedException() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();

        ResponseEntity<ApiError> response = handler.handleGeneric(
                new IllegalStateException("could not execute statement [ERROR: relation \"payments\" does not exist]"),
                new MockHttpServletRequest("POST", "/api/v1/payments/x/settle"));

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody().getMessage()).doesNotContain("relation");
        assertThat(response.getBody().getDetails()).isNullOrEmpty();
    }

    @Test
    void doesNotRevealTheEntityOfAConcurrentModification() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();

        ResponseEntity<ApiError> response = handler.handleConcurrentModification(
                new ObjectOptimisticLockingFailureException("com.example.payments.domain.Payment", UUID.randomUUID()),
                new MockHttpServletRequest("POST", "/api/v1/payments/x/settle"));

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody().getDetails()).isNullOrEmpty();
    }

    private ResponseEntity<String> post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "key-" + UUID.randomUUID());
        return http.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }
}
