package com.example.payments.service;

import com.example.httpsecurity.Caller;
import com.example.payments.api.dto.AuthorizePaymentRequest;
import com.example.payments.api.dto.CreatePaymentRequest;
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
import jakarta.transaction.Transactional;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * The HTTP API's use of the payment state machine. Every operation is made idempotent with the client's
 * Idempotency-Key, and only touches the caller's own payments unless the caller is an operator; the transitions themselves are in {@link PaymentLifecycle}.
 */
@Service
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final IdempotencyService idempotencyService;
    private final PaymentMapper paymentMapper;
    private final PaymentLifecycle lifecycle;
    private final ChangeCause cause;
    private final ProviderRequests requests;
    private final ProviderOperations operations;
    private final ProviderWorker worker;

    public PaymentService(PaymentRepository paymentRepository,
                          IdempotencyService idempotencyService,
                          PaymentMapper paymentMapper,
                          PaymentLifecycle lifecycle,
                          ChangeCause cause,
                          ProviderRequests requests,
                          ProviderOperations operations,
                          ProviderWorker worker) {
        this.paymentRepository = paymentRepository;
        this.idempotencyService = idempotencyService;
        this.paymentMapper = paymentMapper;
        this.lifecycle = lifecycle;
        this.cause = cause;
        this.requests = requests;
        this.operations = operations;
        this.worker = worker;
    }

    @Transactional
    public PaymentResponse createPayment(Caller caller, CreatePaymentRequest request, String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                caller.subject(),
                IdempotencyOperation.CREATE_PAYMENT,
                idempotencyKey,
                createFingerprint(request),
                () -> {
                    cause.isHttpRequestOf(caller.subject());
                    Payment created = lifecycle.create(request.getMerchantReference(), request.getAmount(), request.getCurrency());
                    created.setOwner(caller.subject());     // a managed entity: written when this transaction commits
                    return created;
                }
        );

        return paymentMapper.toResponse(payment);
    }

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

    /** Gives the whole amount back. The provider is asked once per payment, whatever key the request carries. */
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

    /**
     * What a create request asks for. The amount is normalised, so 125.5 and 125.50 are the same request. Authorize
     * and settle are identified by the payment alone: their bodies carry references the service does not act on. A
     * refund is identified by its reason too, because the reason is kept.
     */
    private static String createFingerprint(CreatePaymentRequest request) {
        return request.getMerchantReference() + "|" + request.getAmount().stripTrailingZeros().toPlainString()
                + "|" + request.getCurrency();
    }

    /**
     * A payment this caller may change over HTTP: its own, or any for an operator. Somebody else's is reported as not
     * found, exactly like one that does not exist. One made for an order moves only when the order's saga says so,
     * whoever asks.
     */
    private Payment lockForCaller(Caller caller, UUID paymentId) {
        Payment payment = paymentRepository.lockById(paymentId)
                .filter(found -> caller.subject().equals(found.getOwner()) || caller.has("payments:operate"))
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        if (payment.getOrderId() != null) {
            throw new PaymentBelongsToOrderException(paymentId);
        }
        cause.isHttpRequestOf(caller.subject());
        return payment;
    }
}
