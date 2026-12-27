package com.example.payments.events;

import com.example.messaging.outbox.OutboxWriter;
import com.example.payments.support.PaymentApi;
import com.example.payments.support.PostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

/**
 * The point of the outbox: the state change and its event commit together or not at all.
 * Here the event cannot be written, and the payment must not exist either.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class PaymentEventAtomicityTest {

    /** Sends every request with a token that may do everything; who may do what is in PaymentAccessTest. */
    private TestRestTemplate http;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private OutboxWriter outbox;

    @Autowired
    void callAsSomebodyWhoMayDoEverything(TestRestTemplate anonymous) {
        http = as(anonymous, "olga", "payments:write", "payments:operate", "metrics:read");
    }

    @Test
    void aPaymentIsNotCreatedWhenItsEventCannotBeWritten() {
        String key = "create-" + UUID.randomUUID();
        String merchantReference = "ORDER-" + UUID.randomUUID();
        // Stub the spy behind the transactional proxy; calling through the proxy here, outside a
        // transaction, would trip the MANDATORY check in the test thread instead.
        OutboxWriter spy = AopTestUtils.getUltimateTargetObject(outbox);
        doThrow(new IllegalStateException("outbox unavailable")).when(spy).record(any(), any(), any(), any(), any());

        ResponseEntity<String> response = new PaymentApi(http).create(key, merchantReference);

        assertThat(response.getStatusCode().is5xxServerError()).isTrue();
        assertThat(count("SELECT count(*) FROM payments WHERE merchant_reference = ?", merchantReference))
                .as("no payment without its event")
                .isZero();
        assertThat(count("SELECT count(*) FROM idempotency_records WHERE idempotency_key = ?", key))
                .as("the key is released so the client can retry")
                .isZero();
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
