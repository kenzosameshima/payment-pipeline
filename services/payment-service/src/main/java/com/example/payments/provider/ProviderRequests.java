package com.example.payments.provider;

import com.example.payments.config.PaymentProperties;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.provider.ProviderOperation.Kind;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.repository.RefundRequests;
import com.example.payments.service.PaymentLifecycle;
import com.example.payments.service.exception.InvalidPaymentStateException;
import com.example.payments.service.exception.PaymentNotRefundableException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/**
 * Records what to ask the provider, in the transaction that decided to ask. Nothing is sent from here; see
 * {@link ProviderWorker}. The caller holds the payment's row lock, so two requests for one payment cannot cross.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class ProviderRequests {

    private final ProviderOperations operations;
    private final PaymentRepository payments;
    private final RefundRequests refundRequests;
    private final PaymentLifecycle lifecycle;
    private final PaymentProperties properties;

    public ProviderRequests(ProviderOperations operations, PaymentRepository payments, RefundRequests refundRequests,
                            PaymentLifecycle lifecycle, PaymentProperties properties) {
        this.operations = operations;
        this.payments = payments;
        this.refundRequests = refundRequests;
        this.lifecycle = lifecycle;
        this.properties = properties;
    }

    /** Asks for an authorization, or declines the payment at once if its amount is over the limit of its currency, or its currency has none. */
    public Payment authorize(Payment payment) {
        require(payment, PaymentStatus.CREATED, "Only CREATED payments can be authorized");
        BigDecimal limit = properties.authorizationLimits().get(payment.getCurrency());
        if (limit == null) {
            return lifecycle.decline(payment, "There is no authorization limit for " + payment.getCurrency() + ", so it is not accepted");
        }
        if (payment.getAmount().compareTo(limit) > 0) {
            return lifecycle.decline(payment, "The amount exceeds the authorization limit of " + limit.toPlainString());
        }
        return request(payment, Kind.AUTHORIZE, "The payment is already being authorized");
    }

    public Payment capture(Payment payment) {
        require(payment, PaymentStatus.AUTHORIZED, "Only AUTHORIZED payments can be settled");
        return request(payment, Kind.CAPTURE, "The payment's settlement was already asked for");
    }

    /** Asks for a void. It waits behind whatever the provider has not answered yet, because that decides what there is to undo. */
    public Payment voidPayment(Payment payment) {
        return request(payment, Kind.VOID, "The payment is already being voided");
    }

    /**
     * Asks for the whole amount to be given back, and keeps who wanted that and why.
     *
     * @param requestedBy the subject of the caller's token, or the id of the command
     * @param reason      null for a command, which carries none
     */
    public Payment refund(Payment payment, String requestedBy, String reason) {
        if (payment.getStatus() != PaymentStatus.SETTLED) {
            throw new PaymentNotRefundableException("Only SETTLED payments can be refunded");
        }
        if (operations.find(payment.getId(), Kind.REFUND).isPresent()) {
            throw new PaymentNotRefundableException("The payment's refund was already asked for");
        }
        operations.add(payment.getId(), Kind.REFUND);
        refundRequests.add(payment.getId(), requestedBy, reason);
        return payment;
    }

    private Payment request(Payment payment, Kind kind, String already) {
        if (operations.find(payment.getId(), kind).isPresent()) {
            throw new InvalidPaymentStateException(already);
        }
        payments.flush(); // a payment created in this transaction must be there for the operation to refer to it
        operations.add(payment.getId(), kind);
        return payment;
    }

    private static void require(Payment payment, PaymentStatus status, String message) {
        if (payment.getStatus() != status) {
            throw new InvalidPaymentStateException(message);
        }
    }
}
