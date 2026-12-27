package com.example.messaging.outbox;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxRelayTest {

    @Mock
    private OutboxRepository repository;

    @Mock
    private OutboxPublisher publisher;

    @Mock
    private TransactionTemplate transactions;

    private SimpleMeterRegistry meters;
    private OutboxRelay relay;

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        OutboxProperties properties = new OutboxProperties(10, Duration.ofSeconds(15), Duration.ofHours(24));
        relay = new OutboxRelay(repository, publisher, properties, new OutboxMetrics(meters, repository), transactions);
    }

    @Test
    void doesNothingWhileAnotherInstanceHoldsTheRelayLock() {
        when(repository.tryAdvisoryLock(OutboxRelay.LOCK_KEY)).thenReturn(false);

        assertThat(relay.publishBatch()).isZero();

        verify(repository, never()).findUnpublished(10);
        verifyNoInteractions(publisher);
    }

    @Test
    void publishesInOrderAndMarksEachEventPublished() {
        OutboxRecord first = record(1, "PaymentCreated");
        OutboxRecord second = record(2, "PaymentAuthorized");
        OutboxRecord third = record(3, "PaymentSettled");
        lockAcquiredWith(first, second, third);

        int published = relay.publishBatch();

        assertThat(published).isEqualTo(3);
        InOrder inOrder = inOrder(publisher, repository);
        inOrder.verify(publisher).publish(first);
        inOrder.verify(repository).markPublished(org.mockito.ArgumentMatchers.eq(1L), any(OffsetDateTime.class));
        inOrder.verify(publisher).publish(second);
        inOrder.verify(repository).markPublished(org.mockito.ArgumentMatchers.eq(2L), any(OffsetDateTime.class));
        inOrder.verify(publisher).publish(third);
        inOrder.verify(repository).markPublished(org.mockito.ArgumentMatchers.eq(3L), any(OffsetDateTime.class));
        assertThat(count("outbox.events.published")).isEqualTo(3.0);
        assertThat(count("outbox.publish.failures")).isZero();
    }

    @Test
    void stopsAtTheFirstFailureSoLaterEventsNeverOvertakeEarlierOnes() {
        OutboxRecord first = record(1, "PaymentCreated");
        OutboxRecord second = record(2, "PaymentAuthorized");
        OutboxRecord third = record(3, "PaymentSettled");
        lockAcquiredWith(first, second, third);
        // Lenient: publishing "first" succeeds with the mock's default behaviour, which strict stubs would flag.
        lenient().doThrow(new OutboxPublishException("broker unavailable", null)).when(publisher).publish(second);

        int published = relay.publishBatch();

        assertThat(published).isEqualTo(1);
        verify(repository).markPublished(org.mockito.ArgumentMatchers.eq(1L), any(OffsetDateTime.class));
        verify(repository, never()).markPublished(org.mockito.ArgumentMatchers.eq(2L), any(OffsetDateTime.class));
        verify(repository, never()).markPublished(org.mockito.ArgumentMatchers.eq(3L), any(OffsetDateTime.class));
        verify(publisher, never()).publish(third);
        assertThat(count("outbox.events.published")).isEqualTo(1.0);
        assertThat(count("outbox.publish.failures")).isEqualTo(1.0);
    }

    @Test
    void doesNothingWhenTheOutboxIsEmpty() {
        lockAcquiredWith();

        assertThat(relay.publishBatch()).isZero();

        verifyNoInteractions(publisher);
        verify(repository, never()).markPublished(anyLong(), any(OffsetDateTime.class));
    }

    @Test
    void readsNoMoreThanTheConfiguredBatchSize() {
        lockAcquiredWith();

        relay.publishBatch();

        verify(repository).findUnpublished(10);
    }

    private void lockAcquiredWith(OutboxRecord... records) {
        when(repository.tryAdvisoryLock(OutboxRelay.LOCK_KEY)).thenReturn(true);
        when(repository.findUnpublished(10)).thenReturn(List.of(records));
    }

    private double count(String name) {
        return meters.counter(name).count();
    }

    private static OutboxRecord record(long id, String type) {
        return new OutboxRecord(id, UUID.randomUUID(), UUID.randomUUID(), "payment.events", type, "{}", null, OffsetDateTime.now());
    }
}
