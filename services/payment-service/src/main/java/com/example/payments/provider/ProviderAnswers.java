package com.example.payments.provider;

import com.example.payments.domain.Payment;
import com.example.payments.events.PaymentEventType;
import com.example.payments.events.PaymentEvents;
import com.example.payments.provider.ProviderOperation.Kind;
import com.example.payments.provider.ProviderOperation.Status;
import com.example.payments.repository.ChangeCause;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.service.PaymentLifecycle;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies the provider's answer to the payment: the operation's result, the new state and its event commit together,
 * once, however many attempts were answered.
 */
@Service
public class ProviderAnswers {

    private final ProviderOperations operations;
    private final PaymentRepository payments;
    private final PaymentLifecycle lifecycle;
    private final PaymentEvents events;
    private final ChangeCause cause;

    public ProviderAnswers(ProviderOperations operations, PaymentRepository payments, PaymentLifecycle lifecycle, PaymentEvents events,
                           ChangeCause cause) {
        this.operations = operations;
        this.payments = payments;
        this.lifecycle = lifecycle;
        this.events = events;
        this.cause = cause;
    }

    @Transactional
    public void apply(ProviderOperation operation, ProviderAnswer answer) {
        Payment payment = payments.lockById(operation.paymentId()).orElseThrow();
        if (!operations.complete(operation.id(), answer.approved() ? Status.APPROVED : Status.REFUSED, answer.reference(), answer.reason())) {
            return;
        }
        cause.isAnswerTo(operation.id());
        switch (operation.kind()) {
            case AUTHORIZE -> {
                if (answer.approved()) {
                    lifecycle.authorize(payment);
                } else {
                    lifecycle.decline(payment, answer.reason());
                    dropWaitingVoid(payment, PaymentEventType.PAYMENT_VOIDED, "Nothing to void: the payment was declined");
                }
            }
            case CAPTURE -> {
                if (answer.approved()) {
                    lifecycle.settle(payment);
                    dropWaitingVoid(payment, PaymentEventType.PAYMENT_VOID_REJECTED, "The payment is already SETTLED and cannot be voided");
                } else {
                    events.record(PaymentEventType.PAYMENT_SETTLEMENT_REJECTED, payment, answer.reason());
                }
            }
            case VOID -> {
                if (answer.approved()) {
                    lifecycle.voidPayment(payment);
                } else {
                    events.record(PaymentEventType.PAYMENT_VOID_REJECTED, payment, answer.reason());
                }
            }
            case REFUND -> {
                if (answer.approved()) {
                    lifecycle.refund(payment);
                } else {
                    events.record(PaymentEventType.PAYMENT_REFUND_REJECTED, payment, answer.reason());
                }
            }
        }
    }

    /** A void that was waiting for this answer has nothing left to do, but whoever asked for it still has to hear. */
    private void dropWaitingVoid(Payment payment, PaymentEventType answer, String reason) {
        operations.find(payment.getId(), Kind.VOID)
                .filter(waiting -> operations.cancelUnsent(waiting.id()))
                .ifPresent(waiting -> events.record(answer, payment, reason));
    }
}
