package com.example.payments.provider;

import com.example.observability.Traces;
import com.example.payments.domain.Payment;
import com.example.payments.provider.ProviderOperation.Kind;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.service.PaymentMetrics;
import io.micrometer.tracing.Span;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Carries out the recorded operations: takes one, calls the provider, applies the answer. Each step commits by itself,
 * so no transaction or row lock is held while the provider is called.
 *
 * An operation without an answer is asked again, with the same idempotency key, until there is one. It is never given
 * up or assumed to have failed: the provider may have moved the money and only the answer was lost. That also covers a
 * process that dies during the call, or after it and before the answer was applied.
 */
@Service
public class ProviderWorker {

    private static final Logger log = LoggerFactory.getLogger(ProviderWorker.class);
    private static final Duration POLL = Duration.ofMillis(50);

    private final ProviderOperations operations;
    private final PaymentRepository payments;
    private final ProviderClient provider;
    private final ProviderAnswers answers;
    private final ProviderProperties properties;
    private final PaymentMetrics metrics;
    private final Traces traces;

    public ProviderWorker(ProviderOperations operations, PaymentRepository payments, ProviderClient provider,
                          ProviderAnswers answers, ProviderProperties properties, PaymentMetrics metrics, Traces traces) {
        this.operations = operations;
        this.payments = payments;
        this.provider = provider;
        this.answers = answers;
        this.properties = properties;
        this.metrics = metrics;
        this.traces = traces;
    }

    /** Sends the operations that are ready, at the same time, and returns how many there were. */
    public int runReady() {
        List<ProviderOperation> claimed = operations.claimReady(properties.batchSize(), properties.lease());
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            claimed.forEach(operation -> calls.submit(() -> attempt(operation)));
        }
        return claimed.size();
    }

    /**
     * Sends an operation for a caller who is waiting for it, or waits for whoever is sending it. Returns when there is an
     * answer, when an attempt got none, or after the longest wait; the scheduled runs take it from there.
     */
    public void runNow(UUID paymentId, Kind kind) {
        long deadline = System.nanoTime() + properties.httpWait().toNanos();
        while (System.nanoTime() < deadline) {
            Optional<ProviderOperation> operation = operations.find(paymentId, kind);
            if (operation.isEmpty() || !operation.get().isPending()) {
                return;
            }
            Optional<ProviderOperation> claimed = operations.claim(operation.get().id(), properties.lease());
            if (claimed.isPresent()) {
                attempt(claimed.get());
                return;
            }
            try {
                Thread.sleep(POLL);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Every attempt is a step of the trace that asked for the operation, however much later it is made. */
    private void attempt(ProviderOperation operation) {
        traces.resume(operation.traceparent(), "provider " + operation.kind().name().toLowerCase(Locale.ROOT), Span.Kind.CLIENT,
                () -> callAndApply(operation));
    }

    private void callAndApply(ProviderOperation operation) {
        try {
            Payment payment = payments.findById(operation.paymentId()).orElseThrow();
            ProviderAnswer answer = provider.send(operation, payment);
            answers.apply(operation, answer);
            metrics.providerCalled(operation.kind().name(), answer.approved() ? "approved" : "refused");
        } catch (ProviderNoAnswerException ex) {
            metrics.providerCalled(operation.kind().name(), "no_answer");
            Duration delay = backoff(operation.attempts());
            log.warn("{} of payment {} (attempt {}) will be asked again in {}: {}",
                    operation.kind(), operation.paymentId(), operation.attempts(), delay, ex.getMessage());
            operations.retryAfter(operation, delay);
        } catch (RuntimeException ex) {
            // The answer could not be applied. The lease ends by itself, and asking again gets the same answer.
            log.error("{} of payment {} (attempt {}) failed", operation.kind(), operation.paymentId(), operation.attempts(), ex);
        }
    }

    /** 0.5 s, 1 s, 2 s... up to the longest wait. */
    private Duration backoff(int attempts) {
        Duration delay = Duration.ofMillis(500L << Math.min(attempts - 1, 20));
        return delay.compareTo(properties.maxBackoff()) < 0 ? delay : properties.maxBackoff();
    }
}
