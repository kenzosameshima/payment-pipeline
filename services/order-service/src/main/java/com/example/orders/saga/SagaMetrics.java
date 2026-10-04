package com.example.orders.saga;

import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderStatus;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Locale;

/**
 * Saga health, exposed at /actuator/prometheus.
 *
 * Alert on {@code orders_by_status{status="NEEDS_ATTENTION"}}: those orders need a person. Orders piling up in an
 * AWAITING_* status mean a participant is slow or down.
 *
 * Counts of things that only matter if the transaction commits (a transition, a timeout) are recorded after the
 * commit, so a rolled-back transition is never reported.
 */
@Component
public class SagaMetrics {

    private final MeterRegistry registry;

    public SagaMetrics(MeterRegistry registry, OrderRepository orders) {
        this.registry = registry;
        for (OrderStatus status : OrderStatus.values()) {
            Gauge.builder("orders.by.status", orders, repository -> repository.countByStatus(status))
                    .tag("status", status.name())
                    .description("Orders currently in this status")
                    .register(registry);
        }
    }

    /** What happened to one event: applied, duplicate, ignored_stale, ignored_unknown_order, or not_for_saga. */
    void event(String outcome) {
        registry.counter("orders.saga.events", "outcome", outcome.toLowerCase(Locale.ROOT)).increment();
    }

    /** An order was placed (counted after its transaction commits). */
    public void placed() {
        afterCommit(() -> registry.counter("orders.placed").increment());
    }

    void transitioned(OrderStatus to) {
        afterCommit(() -> registry.counter("orders.saga.transitions", "to", to.name()).increment());
    }

    /** The order was stuck in this status past its deadline. */
    void timedOut(OrderStatus waitingIn) {
        afterCommit(() -> registry.counter("orders.saga.timeouts", "status", waitingIn.name()).increment());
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
