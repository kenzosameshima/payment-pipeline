package com.example.payments.api;

import com.example.payments.support.PaymentApi;
import com.example.payments.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The rules a payment obeys whichever way it is made, seen from the HTTP API. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class PaymentRulesTest {

    @Autowired
    private TestRestTemplate http;

    private PaymentApi api;

    @BeforeEach
    void setUp() {
        api = new PaymentApi(http);
    }

    @Test
    void authorizingAnAmountOverTheLimitDeclinesThePayment() {
        String atTheLimit = PaymentApi.paymentIdOf(api.create(key(), "ORDER-1", "10000.00", "USD"));
        String overTheLimit = PaymentApi.paymentIdOf(api.create(key(), "ORDER-2", "10000.01", "USD"));

        assertThat(status(api.authorize(atTheLimit, key()))).isEqualTo("AUTHORIZED");
        assertThat(status(api.authorize(overTheLimit, key()))).isEqualTo("DECLINED");
        assertThat(api.settle(overTheLimit, key()).getStatusCode().value()).as("a declined payment cannot be settled").isEqualTo(422);
    }

    @Test
    void refusesAnAmountTheCurrencyCannotExpress() {
        assertThat(api.create(key(), "ORDER-1", "10.123", "USD").getStatusCode().value()).as("USD has 2 decimals").isEqualTo(400);
        assertThat(api.create(key(), "ORDER-1", "10.5", "JPY").getStatusCode().value()).as("JPY has none").isEqualTo(400);
        assertThat(api.create(key(), "ORDER-1", "10", "ZZZ").getStatusCode().value()).as("not a currency").isEqualTo(400);
        assertThat(api.create(key(), "ORDER-1", "10.123", "KWD").getStatusCode().value()).as("KWD has 3 decimals").isEqualTo(201);
        assertThat(api.create(key(), "ORDER-1", "10.5000", "USD").getStatusCode().value()).as("trailing zeros are not decimals").isEqualTo(201);
    }

    private static String status(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return JsonPath.read(response.getBody(), "$.status");
    }

    private static String key() {
        return "key-" + UUID.randomUUID();
    }
}
