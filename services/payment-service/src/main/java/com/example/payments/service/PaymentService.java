package com.example.payments.service;

import com.example.payments.api.dto.AuthorizePaymentRequest;
import com.example.payments.api.dto.CreatePaymentRequest;
import com.example.payments.api.dto.PaymentResponse;
import com.example.payments.api.dto.SettlePaymentRequest;
import com.example.payments.domain.IdempotencyOperation;
import com.example.payments.domain.Payment;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.service.exception.PaymentBelongsToOrderException;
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
                createFingerprint(request),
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
                paymentId.toString(),
                () -> lifecycle.authorize(findOwn(paymentId))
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
                paymentId.toString(),
                () -> lifecycle.settle(findOwn(paymentId))
        );

        return paymentMapper.toResponse(payment);
    }

    /**
     * What a create request asks for. The amount is normalised, so 125.5 and 125.50 are the same request. Authorize
     * and settle are identified by the payment alone: their bodies carry references the service does not act on.
     */
    private static String createFingerprint(CreatePaymentRequest request) {
        return request.getMerchantReference() + "|" + request.getAmount().stripTrailingZeros().toPlainString()
                + "|" + request.getCurrency();
    }

    /** A payment the HTTP API may change: one made for an order moves only when the order's saga says so. */
    private Payment findOwn(UUID paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        if (payment.getOrderId() != null) {
            throw new PaymentBelongsToOrderException(paymentId);
        }
        return payment;
    }
}
