package com.example.payments.service;

import com.example.payments.domain.IdempotencyOperation;
import com.example.payments.domain.PaymentStatus;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Business metrics, exposed at /actuator/prometheus.
 *
 * Events that only count if the request succeeds (an operation executed, a payment changed state)
 * are recorded after the surrounding transaction commits. Counting earlier would overstate them
 * whenever the commit later fails, for example on an optimistic-locking conflict. Replays and
 * in-progress rejections do not modify state, so they are recorded immediately.
 */
@Component
public class PaymentMetrics {

    static final String IDEMPOTENCY = "payments.idempotency";
    static final String TRANSITIONS = "payments.transitions";

    private final MeterRegistry registry;

    public PaymentMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void operationExecuted(IdempotencyOperation operation) {
        afterCommit(() -> idempotency(operation, "executed"));
    }

    public void operationReplayed(IdempotencyOperation operation) {
        idempotency(operation, "replayed");
    }

    public void operationInProgress(IdempotencyOperation operation) {
        idempotency(operation, "in_progress");
    }

    /** One command from the order service was handled; the outcome is the handler's. Counted after its transaction. */
    public void commandHandled(String outcome) {
        registry.counter("payments.commands", "outcome", outcome).increment();
    }

    /** One call to the payment provider ended: approved, refused or no_answer. */
    public void providerCalled(String kind, String outcome) {
        registry.counter("payments.provider.calls", "kind", kind, "outcome", outcome).increment();
    }

    public void paymentTransitioned(PaymentStatus newStatus) {
        afterCommit(() -> registry.counter(TRANSITIONS, "status", newStatus.name()).increment());
    }

    private void idempotency(IdempotencyOperation operation, String outcome) {
        registry.counter(IDEMPOTENCY, "operation", operation.name(), "outcome", outcome).increment();
    }

    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
