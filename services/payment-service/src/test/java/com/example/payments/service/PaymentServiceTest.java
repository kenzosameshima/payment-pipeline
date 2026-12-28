package com.example.payments.service;

import com.example.httpsecurity.Caller;
import com.example.payments.api.dto.AuthorizePaymentRequest;
import com.example.payments.api.dto.PaymentResponse;
import com.example.payments.api.dto.SettlePaymentRequest;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.service.exception.InvalidPaymentStateException;
import com.example.payments.service.exception.PaymentNotFoundException;
import com.example.payments.support.OrderlessPayments;
import com.example.payments.support.PostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Not a slice test in one transaction: the service commits its request before it calls the payment provider. */
@SpringBootTest(properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class PaymentServiceTest {

    private static final Caller OLGA = new Caller("olga", Set.of("payments:operate"));

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PaymentService paymentService;

    @Test
    void authorizePaymentShouldUpdateStatusWhenCreated() {
        // Setup: A payment in CREATED state
        UUID paymentId = UUID.fromString(OrderlessPayments.create(jdbc, "ORDER-2002", "100.00", "USD"));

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
        // Setup: Authorize a payment
        UUID paymentId = UUID.fromString(OrderlessPayments.create(jdbc, "ORDER-3003", "50.00", "GBP"));

        AuthorizePaymentRequest authRequest = new AuthorizePaymentRequest();
        authRequest.setAuthorizationCode("AUTH-002");
        paymentService.authorizePayment(OLGA, paymentId, authRequest, "idem-auth-3");

        // Act & Assert: Try to authorize again, should fail
        assertThrows(InvalidPaymentStateException.class,
                () -> paymentService.authorizePayment(OLGA, paymentId, authRequest, "idem-auth-3-again"));
    }

    @Test
    void settlePaymentShouldUpdateStatusWhenAuthorized() {
        // Setup: Authorize a payment
        UUID paymentId = UUID.fromString(OrderlessPayments.create(jdbc, "ORDER-4004", "75.50", "EUR"));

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
