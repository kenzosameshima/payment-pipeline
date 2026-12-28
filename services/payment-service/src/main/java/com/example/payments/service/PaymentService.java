package com.example.payments.service;

import com.example.httpsecurity.Caller;
import com.example.payments.api.dto.AuthorizePaymentRequest;
import com.example.payments.api.dto.PaymentResponse;
import com.example.payments.api.dto.RefundPaymentRequest;
import com.example.payments.api.dto.SettlePaymentRequest;
import com.example.payments.domain.IdempotencyOperation;
import com.example.payments.domain.Payment;
import com.example.payments.provider.ProviderOperation.Kind;
import com.example.payments.provider.ProviderOperation.Status;
import com.example.payments.provider.ProviderOperations;
import com.example.payments.provider.ProviderRequests;
import com.example.payments.provider.ProviderWorker;
import com.example.payments.repository.ChangeCause;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.service.exception.PaymentBelongsToOrderException;
import com.example.payments.service.exception.PaymentNotFoundException;
import com.example.payments.service.exception.PaymentRefusedException;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * The HTTP API's use of the payment state machine. Every operation is made idempotent with the client's
 * Idempotency-Key. It finishes payments that were made for no order, when callers could still make them here; it makes none.
 * The transitions themselves are in {@link PaymentLifecycle}.
 */
@Service
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final IdempotencyService idempotencyService;
    private final PaymentMapper paymentMapper;
    private final ChangeCause cause;
    private final ProviderRequests requests;
    private final ProviderOperations operations;
    private final ProviderWorker worker;

    public PaymentService(PaymentRepository paymentRepository,
                          IdempotencyService idempotencyService,
                          PaymentMapper paymentMapper,
                          ChangeCause cause,
                          ProviderRequests requests,
                          ProviderOperations operations,
                          ProviderWorker worker) {
        this.paymentRepository = paymentRepository;
        this.idempotencyService = idempotencyService;
        this.paymentMapper = paymentMapper;
        this.cause = cause;
        this.requests = requests;
        this.operations = operations;
        this.worker = worker;
    }

    /** The payment alone identifies this request, and a settlement: their bodies carry references the service does not act on. */
    public PaymentResponse authorizePayment(Caller caller,
                                            UUID paymentId,
                                            AuthorizePaymentRequest request,
                                            String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                caller.subject(),
                IdempotencyOperation.AUTHORIZE_PAYMENT,
                idempotencyKey,
                paymentId.toString(),
                () -> requests.authorize(lockForCaller(caller, paymentId))
        );

        return answer(payment.getId(), Kind.AUTHORIZE);
    }

    public PaymentResponse settlePayment(Caller caller,
                                         UUID paymentId,
                                         SettlePaymentRequest request,
                                         String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                caller.subject(),
                IdempotencyOperation.SETTLE_PAYMENT,
                idempotencyKey,
                paymentId.toString(),
                () -> requests.capture(lockForCaller(caller, paymentId))
        );

        return answer(payment.getId(), Kind.CAPTURE);
    }

    /**
     * Gives the whole amount back. The provider is asked once per payment, whatever key the request
     * carries. The reason is kept, so another reason is another request.
     */
    public PaymentResponse refundPayment(Caller caller,
                                         UUID paymentId,
                                         RefundPaymentRequest request,
                                         String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                caller.subject(),
                IdempotencyOperation.REFUND_PAYMENT,
                idempotencyKey,
                paymentId + "|" + request.getReason(),
                () -> requests.refund(lockForCaller(caller, paymentId), caller.subject(), request.getReason())
        );

        return answer(payment.getId(), Kind.REFUND);
    }

    /**
     * The request is committed; gets the provider's answer to it. Without one the payment is returned as it is, still
     * waiting, and the worker keeps asking. No transaction is open here, so none is held during the call.
     */
    private PaymentResponse answer(UUID paymentId, Kind kind) {
        worker.runNow(paymentId, kind);
        // A refused authorization is a DECLINED payment. A refused settlement or refund leaves no trace on the payment itself.
        operations.find(paymentId, kind)
                .filter(operation -> kind != Kind.AUTHORIZE && operation.status() == Status.REFUSED)
                .ifPresent(operation -> {
                    throw new PaymentRefusedException(operation.reason());
                });
        return paymentMapper.toResponse(paymentRepository.findById(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId)));
    }

    /** A payment that may be moved over HTTP. One made for an order moves only when the order's saga says so, whoever asks. */
    private Payment lockForCaller(Caller caller, UUID paymentId) {
        Payment payment = paymentRepository.lockById(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId));
        if (payment.getOrderId() != null) {
            throw new PaymentBelongsToOrderException(paymentId);
        }
        cause.isHttpRequestOf(caller.subject());
        return payment;
    }
}
