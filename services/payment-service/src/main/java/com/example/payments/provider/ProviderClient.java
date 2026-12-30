package com.example.payments.provider;

import com.example.payments.domain.Payment;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Map;

/** Speaks the payment provider's HTTP API. */
@Component
public class ProviderClient {

    private record Body(String result, String reference, String reason) {
    }

    private static final int MAX_TEXT = 255;

    private final RestClient http;

    /** @param builder Spring Boot's, so that calls are measured and are steps of the trace they are made in */
    public ProviderClient(ProviderProperties properties, RestClient.Builder builder) {
        if (!properties.apiKey().isBlank()) {
            builder.defaultHeaders(headers -> headers.setBearerAuth(properties.apiKey()));
        }
        this.http = builder
                .baseUrl(properties.baseUrl())
                .requestFactory(ClientHttpRequestFactoryBuilder.jdk().build(ClientHttpRequestFactorySettings.defaults()
                        // The client would take the key along to wherever the answer points.
                        .withRedirects(ClientHttpRequestFactorySettings.Redirects.DONT_FOLLOW)
                        .withConnectTimeout(properties.connectTimeout())
                        .withReadTimeout(properties.readTimeout())))
                .build();
    }

    /**
     * Makes one attempt. Only an explicit approval or refusal counts as an answer. Anything else, a 4xx included,
     * says nothing certain about the money, so it is reported as no answer and never as a refusal.
     */
    public ProviderAnswer send(ProviderOperation operation, Payment payment) {
        String paymentId = payment.getId().toString();
        Body body;
        try {
            body = http.post()
                    .uri(switch (operation.kind()) {
                        case AUTHORIZE -> "/v1/authorizations";
                        case CAPTURE -> "/v1/captures";
                        case VOID -> "/v1/voids";
                        case REFUND -> "/v1/refunds";
                    })
                    .header("Idempotency-Key", operation.id().toString())
                    .body(operation.kind() == ProviderOperation.Kind.AUTHORIZE
                            ? Map.of("paymentId", paymentId, "amount", payment.getAmount().toPlainString(), "currency", payment.getCurrency())
                            : Map.of("paymentId", paymentId))
                    .retrieve()
                    .body(Body.class);
        } catch (RestClientException ex) {
            throw new ProviderNoAnswerException("The provider gave no answer: " + ex.getMessage(), ex);
        }
        if (body != null && "APPROVED".equals(body.result())) {
            return new ProviderAnswer(true, limit(body.reference()), null);
        }
        if (body != null && "REFUSED".equals(body.result())) {
            return new ProviderAnswer(false, null, body.reason() == null ? "Refused by the payment provider" : limit(body.reason()));
        }
        throw new ProviderNoAnswerException("The provider's answer is neither an approval nor a refusal", null);
    }

    private static String limit(String text) {
        return text == null || text.length() <= MAX_TEXT ? text : text.substring(0, MAX_TEXT);
    }
}
