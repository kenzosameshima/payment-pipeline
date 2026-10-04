package com.example.payments.service;

import com.example.payments.api.dto.AuthorizePaymentRequest;
import com.example.payments.api.dto.CreatePaymentRequest;
import com.example.payments.api.dto.PaymentResponse;
import com.example.payments.api.dto.SettlePaymentRequest;
import com.example.payments.domain.IdempotencyOperation;
import com.example.payments.domain.Payment;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.service.exception.PaymentNotFoundException;
import jakarta.transaction.Transactional;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * The HTTP API's use of the payment state machine. Every operation is made idempotent with the client's
 * Idempotency-Key; the transitions themselves are in {@link PaymentLifecycle}.
 */
@Service
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final IdempotencyService idempotencyService;
    private final PaymentMapper paymentMapper;
    private final PaymentLifecycle lifecycle;

    public PaymentService(PaymentRepository paymentRepository,
                          IdempotencyService idempotencyService,
                          PaymentMapper paymentMapper,
                          PaymentLifecycle lifecycle) {
        this.paymentRepository = paymentRepository;
        this.idempotencyService = idempotencyService;
        this.paymentMapper = paymentMapper;
        this.lifecycle = lifecycle;
    }

    @Transactional
    public PaymentResponse createPayment(CreatePaymentRequest request, String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                IdempotencyOperation.CREATE_PAYMENT,
                idempotencyKey,
                () -> lifecycle.create(request.getMerchantReference(), request.getAmount(), request.getCurrency())
        );

        return paymentMapper.toResponse(payment);
    }

    @Transactional
    public PaymentResponse authorizePayment(UUID paymentId,
                                            AuthorizePaymentRequest request,
                                            String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                IdempotencyOperation.AUTHORIZE_PAYMENT,
                idempotencyKey,
                () -> lifecycle.authorize(find(paymentId))
        );

        return paymentMapper.toResponse(payment);
    }

    @Transactional
    public PaymentResponse settlePayment(UUID paymentId,
                                         SettlePaymentRequest request,
                                         String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                IdempotencyOperation.SETTLE_PAYMENT,
                idempotencyKey,
                () -> lifecycle.settle(find(paymentId))
        );

        return paymentMapper.toResponse(payment);
    }

    private Payment find(UUID paymentId) {
        return paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
    }
}
