package com.example.payments.outbox;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxRelayTest {

    @Mock
    private OutboxEventRepository repository;

    @Mock
    private OutboxPublisher publisher;

    @Mock
    private TransactionTemplate transactions;

    private SimpleMeterRegistry meters;
    private OutboxRelay relay;

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        OutboxProperties properties = new OutboxProperties("payment.events", 10, Duration.ofSeconds(15), Duration.ofHours(24));
        relay = new OutboxRelay(repository, publisher, properties, new OutboxMetrics(meters, repository), transactions);
    }

    @Test
    void doesNothingWhileAnotherInstanceHoldsTheRelayLock() {
        when(repository.tryAdvisoryLock(OutboxRelay.LOCK_KEY)).thenReturn(false);

        assertThat(relay.publishBatch()).isZero();

        verify(repository, never()).findUnpublished(any());
        verifyNoInteractions(publisher);
    }

    @Test
    void publishesInOrderAndMarksEachEventPublished() {
        OutboxEvent first = event("PaymentCreated");
        OutboxEvent second = event("PaymentAuthorized");
        OutboxEvent third = event("PaymentSettled");
        lockAcquiredWith(first, second, third);

        int published = relay.publishBatch();

        assertThat(published).isEqualTo(3);
        InOrder inOrder = inOrder(publisher);
        inOrder.verify(publisher).publish(first);
        inOrder.verify(publisher).publish(second);
        inOrder.verify(publisher).publish(third);
        assertThat(List.of(first, second, third)).allSatisfy(e -> assertThat(e.getPublishedAt()).isNotNull());
        assertThat(count("outbox.events.published")).isEqualTo(3.0);
        assertThat(count("outbox.publish.failures")).isZero();
    }

    @Test
    void stopsAtTheFirstFailureSoLaterEventsNeverOvertakeEarlierOnes() {
        OutboxEvent first = event("PaymentCreated");
        OutboxEvent second = event("PaymentAuthorized");
        OutboxEvent third = event("PaymentSettled");
        lockAcquiredWith(first, second, third);
        // Lenient: publishing "first" succeeds with the mock's default behaviour, which strict stubs would flag.
        lenient().doThrow(new OutboxPublishException("broker unavailable", null)).when(publisher).publish(second);

        int published = relay.publishBatch();

        assertThat(published).isEqualTo(1);
        assertThat(first.getPublishedAt()).as("acknowledged before the failure").isNotNull();
        assertThat(second.getPublishedAt()).as("failed: stays in the outbox").isNull();
        assertThat(third.getPublishedAt()).as("not attempted: would overtake the failed event").isNull();
        verify(publisher, never()).publish(third);
        assertThat(count("outbox.events.published")).isEqualTo(1.0);
        assertThat(count("outbox.publish.failures")).isEqualTo(1.0);
    }

    @Test
    void doesNothingWhenTheOutboxIsEmpty() {
        lockAcquiredWith();

        assertThat(relay.publishBatch()).isZero();

        verifyNoInteractions(publisher);
    }

    @Test
    void readsNoMoreThanTheConfiguredBatchSize() {
        lockAcquiredWith();

        relay.publishBatch();

        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findUnpublished(page.capture());
        assertThat(page.getValue().getPageSize()).isEqualTo(10);
    }

    private void lockAcquiredWith(OutboxEvent... events) {
        when(repository.tryAdvisoryLock(OutboxRelay.LOCK_KEY)).thenReturn(true);
        when(repository.findUnpublished(any(Pageable.class))).thenReturn(List.of(events));
    }

    private double count(String name) {
        return meters.counter(name).count();
    }

    private static OutboxEvent event(String type) {
        return new OutboxEvent(UUID.randomUUID(), UUID.randomUUID(), type, "{}", OffsetDateTime.now());
    }
}
