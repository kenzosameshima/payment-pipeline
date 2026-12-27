package com.example.payments.service;

import com.example.httpsecurity.Caller;
import com.example.messaging.outbox.OutboxRepository;
import com.example.messaging.outbox.OutboxWriter;
import com.example.payments.api.dto.AuthorizePaymentRequest;
import com.example.payments.api.dto.CreatePaymentRequest;
import com.example.payments.api.dto.PaymentResponse;
import com.example.payments.api.dto.SettlePaymentRequest;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.repository.IdempotencyRecordRepository;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.service.exception.InvalidPaymentStateException;
import com.example.payments.service.exception.PaymentNotFoundException;
import com.example.payments.config.JacksonConfig;
import com.example.payments.config.PaymentConfig;
import com.example.payments.events.PaymentEvents;
import com.example.payments.support.PostgresTestConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

import java.math.BigDecimal;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({PostgresTestConfig.class, PaymentService.class, IdempotencyService.class, PaymentMapper.class,
        PaymentMetrics.class, SimpleMeterRegistry.class, PaymentLifecycle.class, PaymentEvents.class, OutboxWriter.class, OutboxRepository.class,
        JacksonConfig.class, PaymentConfig.class})
@ImportAutoConfiguration(JdbcClientAutoConfiguration.class)
class PaymentServiceTest {

    private static final Caller OLGA = new Caller("olga", Set.of("payments:write", "payments:operate"));

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private IdempotencyRecordRepository idempotencyRecordRepository;

    @Autowired
    private PaymentService paymentService;

    @Test
    void createPaymentShouldPersistAndReturnResponse() {
        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setMerchantReference("ORDER-1001");
        request.setAmount(new BigDecimal("125.20"));
        request.setCurrency("USD");

        PaymentResponse response = paymentService.createPayment(OLGA, request, "idem-1");

        assertNotNull(response.getPaymentId());
        assertEquals("ORDER-1001", response.getMerchantReference());
        // BigDecimal.equals is scale-sensitive: amounts are held at the column scale (4), so the
        // original response matches idempotent replays read back from the database.
        assertEquals(new BigDecimal("125.2000"), response.getAmount());
        assertEquals("USD", response.getCurrency());
        assertEquals(PaymentStatus.CREATED, response.getStatus());
        assertNotNull(response.getCreatedAt());
    }

    @Test
    void authorizePaymentShouldUpdateStatusWhenCreated() {
        // Setup: Create a payment in CREATED state
        CreatePaymentRequest createRequest = new CreatePaymentRequest();
        createRequest.setMerchantReference("ORDER-2002");
        createRequest.setAmount(new BigDecimal("100.00"));
        createRequest.setCurrency("USD");
        PaymentResponse createResponse = paymentService.createPayment(OLGA, createRequest, "idem-create");
        UUID paymentId = createResponse.getPaymentId();

        // Act: Authorize the payment
        AuthorizePaymentRequest authRequest = new AuthorizePaymentRequest();
        authRequest.setAuthorizationCode("AUTH-001");
        PaymentResponse authResponse = paymentService.authorizePayment(OLGA, paymentId, authRequest, "idem-auth");

        // Assert: Status should be AUTHORIZED
        assertEquals(PaymentStatus.AUTHORIZED, authResponse.getStatus());
        assertNotNull(authResponse.getAuthorizedAt());
        assertEquals(paymentId, authResponse.getPaymentId());
    }

    @Test
    void authorizePaymentShouldFailWhenPaymentNotInCreatedState() {
        // Setup: Create and authorize a payment
        CreatePaymentRequest createRequest = new CreatePaymentRequest();
        createRequest.setMerchantReference("ORDER-3003");
        createRequest.setAmount(new BigDecimal("50.00"));
        createRequest.setCurrency("GBP");
        PaymentResponse createResponse = paymentService.createPayment(OLGA, createRequest, "idem-create-3");
        UUID paymentId = createResponse.getPaymentId();

        AuthorizePaymentRequest authRequest = new AuthorizePaymentRequest();
        authRequest.setAuthorizationCode("AUTH-002");
        paymentService.authorizePayment(OLGA, paymentId, authRequest, "idem-auth-3");

        // Act & Assert: Try to authorize again, should fail
        assertThrows(InvalidPaymentStateException.class,
                () -> paymentService.authorizePayment(OLGA, paymentId, authRequest, "idem-auth-3-again"));
    }

    @Test
    void settlePaymentShouldUpdateStatusWhenAuthorized() {
        // Setup: Create and authorize a payment
        CreatePaymentRequest createRequest = new CreatePaymentRequest();
        createRequest.setMerchantReference("ORDER-4004");
        createRequest.setAmount(new BigDecimal("75.50"));
        createRequest.setCurrency("EUR");
        PaymentResponse createResponse = paymentService.createPayment(OLGA, createRequest, "idem-create-4");
        UUID paymentId = createResponse.getPaymentId();

        AuthorizePaymentRequest authRequest = new AuthorizePaymentRequest();
        authRequest.setAuthorizationCode("AUTH-003");
        paymentService.authorizePayment(OLGA, paymentId, authRequest, "idem-auth-4");

        // Act: Settle the payment
        SettlePaymentRequest settleRequest = new SettlePaymentRequest();
        settleRequest.setSettlementReference("SET-001");
        PaymentResponse settleResponse = paymentService.settlePayment(OLGA, paymentId, settleRequest, "idem-settle-4");

        // Assert: Status should be SETTLED
        assertEquals(PaymentStatus.SETTLED, settleResponse.getStatus());
        assertNotNull(settleResponse.getSettledAt());
        assertEquals(paymentId, settleResponse.getPaymentId());
    }

    @Test
    void settlePaymentShouldFailWhenMissingPayment() {
        UUID nonExistentPaymentId = UUID.randomUUID();

        SettlePaymentRequest request = new SettlePaymentRequest();
        request.setSettlementReference("SET-002");

        assertThrows(PaymentNotFoundException.class,
                () -> paymentService.settlePayment(OLGA, nonExistentPaymentId, request, "idem-settle-missing"));
    }
}
