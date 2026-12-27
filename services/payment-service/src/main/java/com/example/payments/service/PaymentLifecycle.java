package com.example.payments.service;

import com.example.messaging.MessagingTime;
import com.example.payments.config.PaymentProperties;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.events.PaymentEventType;
import com.example.payments.events.PaymentEvents;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.service.exception.InvalidPaymentStateException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.UUID;

/**
 * The payment state machine, and nothing else:
 *
 * <pre>
 * CREATED --authorize--> AUTHORIZED --settle--> SETTLED
 *    |                       |
 *    +--decline--> DECLINED  +--void--> VOIDED   (void is also allowed from CREATED)
 * </pre>
 *
 * Each transition changes the payment, counts it, and records its event in the outbox. All of that happens in
 * the caller's transaction, and the caller decides how a repeated request is made harmless: the HTTP API with
 * an idempotency key, the command consumer with the record of applied commands.
 */
@Service
public class PaymentLifecycle {

    /**
     * Scale of payments.amount (NUMERIC(19,4)). Holding the amount at the stored scale from the start
     * makes the response to the original request identical to every replay, which is read back from
     * the database. Callers validate that the amount has at most this many decimals, so this never rounds.
     */
    private static final int AMOUNT_SCALE = 4;

    private final PaymentRepository paymentRepository;
    private final PaymentMetrics metrics;
    private final PaymentEvents events;
    private final PaymentProperties properties;

    public PaymentLifecycle(PaymentRepository paymentRepository, PaymentMetrics metrics, PaymentEvents events,
                            PaymentProperties properties) {
        this.paymentRepository = paymentRepository;
        this.metrics = metrics;
        this.events = events;
        this.properties = properties;
    }

    public Payment create(String merchantReference, BigDecimal amount, String currency) {
        return create(null, merchantReference, amount, currency);
    }

    /** A payment for an order. Its merchant reference is the order id too, for whoever reads it; nothing looks it up by that. */
    public Payment createForOrder(UUID orderId, BigDecimal amount, String currency) {
        return create(orderId, orderId.toString(), amount, currency);
    }

    private Payment create(UUID orderId, String merchantReference, BigDecimal amount, String currency) {
        OffsetDateTime now = MessagingTime.now();

        Payment payment = new Payment();
        payment.setId(UUID.randomUUID());
        payment.setOrderId(orderId);
        payment.setMerchantReference(merchantReference);
        payment.setAmount(amount.setScale(AMOUNT_SCALE));
        payment.setCurrency(currency.toUpperCase(Locale.ROOT));
        payment.setStatus(PaymentStatus.CREATED);
        payment.setCreatedAt(now);
        payment.setUpdatedAt(now);

        return saveAndRecord(payment, PaymentStatus.CREATED, PaymentEventType.PAYMENT_CREATED, null);
    }

    /** Authorizes the payment, or declines it if its amount is over the limit: check the status of what is returned. */
    public Payment authorize(Payment payment) {
        require(payment, "Only CREATED payments can be authorized", PaymentStatus.CREATED);
        if (payment.getAmount().compareTo(properties.authorizationLimit()) > 0) {
            return decline(payment, "The amount exceeds the authorization limit of " + properties.authorizationLimit().toPlainString());
        }

        OffsetDateTime now = MessagingTime.now();
        payment.setStatus(PaymentStatus.AUTHORIZED);
        payment.setAuthorizedAt(now);
        payment.setUpdatedAt(now);

        return saveAndRecord(payment, PaymentStatus.AUTHORIZED, PaymentEventType.PAYMENT_AUTHORIZED, null);
    }

    public Payment decline(Payment payment, String reason) {
        require(payment, "Only CREATED payments can be declined", PaymentStatus.CREATED);

        payment.setStatus(PaymentStatus.DECLINED);
        payment.setDeclineReason(reason);
        payment.setUpdatedAt(MessagingTime.now());

        return saveAndRecord(payment, PaymentStatus.DECLINED, PaymentEventType.PAYMENT_DECLINED, reason);
    }

    public Payment settle(Payment payment) {
        require(payment, "Only AUTHORIZED payments can be settled", PaymentStatus.AUTHORIZED);

        OffsetDateTime now = MessagingTime.now();
        payment.setStatus(PaymentStatus.SETTLED);
        payment.setSettledAt(now);
        payment.setUpdatedAt(now);

        return saveAndRecord(payment, PaymentStatus.SETTLED, PaymentEventType.PAYMENT_SETTLED, null);
    }

    public Payment voidPayment(Payment payment) {
        require(payment, "Only CREATED or AUTHORIZED payments can be voided", PaymentStatus.CREATED, PaymentStatus.AUTHORIZED);

        OffsetDateTime now = MessagingTime.now();
        payment.setStatus(PaymentStatus.VOIDED);
        payment.setVoidedAt(now);
        payment.setUpdatedAt(now);

        return saveAndRecord(payment, PaymentStatus.VOIDED, PaymentEventType.PAYMENT_VOIDED, null);
    }

    private Payment saveAndRecord(Payment payment, PaymentStatus newStatus, PaymentEventType event, String reason) {
        metrics.paymentTransitioned(newStatus);
        Payment saved = paymentRepository.save(payment);
        events.record(event, saved, reason);
        return saved;
    }

    private static void require(Payment payment, String message, PaymentStatus... allowed) {
        for (PaymentStatus status : allowed) {
            if (payment.getStatus() == status) {
                return;
            }
        }
        throw new InvalidPaymentStateException(message);
    }
}
