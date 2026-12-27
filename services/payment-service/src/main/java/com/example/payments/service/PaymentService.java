package com.example.payments.service;

import com.example.httpsecurity.Caller;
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
 * Idempotency-Key, and only touches the caller's own payments unless the caller is an operator; the transitions themselves are in {@link PaymentLifecycle}.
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
    public PaymentResponse createPayment(Caller caller, CreatePaymentRequest request, String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                caller.subject(),
                IdempotencyOperation.CREATE_PAYMENT,
                idempotencyKey,
                createFingerprint(request),
                () -> {
                    Payment created = lifecycle.create(request.getMerchantReference(), request.getAmount(), request.getCurrency());
                    created.setOwner(caller.subject());     // a managed entity: written when this transaction commits
                    return created;
                }
        );

        return paymentMapper.toResponse(payment);
    }

    @Transactional
    public PaymentResponse authorizePayment(Caller caller,
                                            UUID paymentId,
                                            AuthorizePaymentRequest request,
                                            String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                caller.subject(),
                IdempotencyOperation.AUTHORIZE_PAYMENT,
                idempotencyKey,
                paymentId.toString(),
                () -> lifecycle.authorize(findForCaller(caller, paymentId))
        );

        return paymentMapper.toResponse(payment);
    }

    @Transactional
    public PaymentResponse settlePayment(Caller caller,
                                         UUID paymentId,
                                         SettlePaymentRequest request,
                                         String idempotencyKey) {
        Payment payment = idempotencyService.execute(
                caller.subject(),
                IdempotencyOperation.SETTLE_PAYMENT,
                idempotencyKey,
                paymentId.toString(),
                () -> lifecycle.settle(findForCaller(caller, paymentId))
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

    /**
     * A payment this caller may change over HTTP: its own, or any for an operator. Somebody else's is reported as not
     * found, exactly like one that does not exist. One made for an order moves only when the order's saga says so,
     * whoever asks.
     */
    private Payment findForCaller(Caller caller, UUID paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
                .filter(found -> caller.subject().equals(found.getOwner()) || caller.has("payments:operate"))
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        if (payment.getOrderId() != null) {
            throw new PaymentBelongsToOrderException(paymentId);
        }
        return payment;
    }
}
