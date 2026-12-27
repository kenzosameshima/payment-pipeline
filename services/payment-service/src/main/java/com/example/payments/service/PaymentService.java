package com.example.payments.service;

import com.example.payments.api.dto.AuthorizePaymentRequest;
import com.example.payments.api.dto.CreatePaymentRequest;
import com.example.payments.api.dto.PaymentResponse;
import com.example.payments.api.dto.SettlePaymentRequest;
import com.example.payments.domain.IdempotencyOperation;
import com.example.payments.domain.Payment;
import com.example.payments.provider.ProviderOperation.Kind;
import com.example.payments.provider.ProviderOperation.Status;
import com.example.payments.provider.ProviderOperations;
import com.example.payments.provider.ProviderRequests;
import com.example.payments.provider.ProviderWorker;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.service.exception.PaymentBelongsToOrderException;
import com.example.payments.service.exception.PaymentNotFoundException;
import com.example.payments.service.exception.PaymentRefusedException;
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
    private final ProviderRequests requests;
    private final ProviderOperations operations;
    private final ProviderWorker worker;

    public PaymentService(PaymentRepository paymentRepository,
                          IdempotencyService idempotencyService,
                          PaymentMapper paymentMapper,
                          PaymentLifecycle lifecycle,
                          ProviderRequests requests,
                          ProviderOperations operations,
                          ProviderWorker worker) {
        this.paymentRepository = paymentRepository;
        this.idempotencyService = idempotencyService;
        this.paymentMapper = paymentMapper;
        this.lifecycle = lifecycle;
        this.requests = requests;
        this.operations = operations;
        this.worker = worker;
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

    public PaymentResponse authorizePayment(UUID paymentId,
                                            AuthorizePaymentRequest request,
                                            String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                IdempotencyOperation.AUTHORIZE_PAYMENT,
                idempotencyKey,
                paymentId.toString(),
                () -> requests.authorize(lockOwn(paymentId))
        );

        return answer(payment.getId(), Kind.AUTHORIZE);
    }

    public PaymentResponse settlePayment(UUID paymentId,
                                         SettlePaymentRequest request,
                                         String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                IdempotencyOperation.SETTLE_PAYMENT,
                idempotencyKey,
                paymentId.toString(),
                () -> requests.capture(lockOwn(paymentId))
        );

        return answer(payment.getId(), Kind.CAPTURE);
    }

    /**
     * The request is committed; gets the provider's answer to it. Without one the payment is returned as it is, still
     * waiting, and the worker keeps asking. No transaction is open here, so none is held during the call.
     */
    private PaymentResponse answer(UUID paymentId, Kind kind) {
        worker.runNow(paymentId, kind);
        // A refused authorization is a DECLINED payment. A refused settlement leaves no trace on the payment itself.
        operations.find(paymentId, kind)
                .filter(operation -> kind == Kind.CAPTURE && operation.status() == Status.REFUSED)
                .ifPresent(operation -> {
                    throw new PaymentRefusedException(operation.reason());
                });
        return paymentMapper.toResponse(paymentRepository.findById(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId)));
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
    private Payment lockOwn(UUID paymentId) {
        Payment payment = paymentRepository.lockById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        if (payment.getOrderId() != null) {
            throw new PaymentBelongsToOrderException(paymentId);
        }
        return payment;
    }
}
