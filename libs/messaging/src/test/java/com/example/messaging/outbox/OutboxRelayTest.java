package com.example.messaging.outbox;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxRelayTest {

    private static final int BATCH_SIZE = 4;
    private static final UUID ORDER_A = UUID.randomUUID();
    private static final UUID ORDER_B = UUID.randomUUID();

    private final OutboxRepository repository = mock(OutboxRepository.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final Broker broker = new Broker();
    private final List<Long> marked = new ArrayList<>();
    private OutboxRelay relay;

    @BeforeEach
    void setUp() {
        OutboxProperties properties = new OutboxProperties(BATCH_SIZE, Duration.ofSeconds(15), Duration.ofHours(24));
        relay = new OutboxRelay(repository, broker, properties, new OutboxMetrics(meters, repository), transactions);
        when(repository.tryAdvisoryLock(OutboxRelay.LOCK_KEY)).thenReturn(true);
        doAnswer(call -> marked.addAll(call.getArgument(0))).when(repository).markPublished(anyList(), any(OffsetDateTime.class));
    }

    @Test
    void doesNothingWhileAnotherInstanceHoldsTheRelayLock() {
        when(repository.tryAdvisoryLock(OutboxRelay.LOCK_KEY)).thenReturn(false);

        assertThat(relay.publishBatch()).isZero();

        verify(repository, never()).findUnpublished(anyInt());
        assertThat(broker.sent).isEmpty();
    }

    @Test
    void publishesOldestFirstAndMarksWhatTheBrokerHas() {
        waiting(record(1, ORDER_A), record(2, ORDER_B), record(3, ORDER_A));

        assertThat(relay.publishBatch()).isEqualTo(3);

        assertThat(broker.sent).containsExactly(1L, 2L, 3L);
        assertThat(marked).containsExactly(1L, 2L, 3L);
        assertThat(count("outbox.events.published")).isEqualTo(3.0);
        assertThat(count("outbox.publish.failures")).isZero();
    }

    @Test
    void sendsDifferentKeysTogetherButOneKeyInTurn() {
        CompletableFuture<Void> first = broker.holds(1);
        CompletableFuture<Void> other = broker.holds(2);
        waiting(record(1, ORDER_A), record(2, ORDER_B), record(3, ORDER_A));

        CompletableFuture<Integer> run = CompletableFuture.supplyAsync(relay::publishBatch);

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(broker.sent).as("order B does not wait for order A's answer").containsExactly(1L, 2L));
        other.complete(null);
        assertThat(run).as("order A's second message waits for its first").isNotDone();
        assertThat(broker.sent).containsExactly(1L, 2L);

        first.complete(null);
        assertThat(run.orTimeout(5, TimeUnit.SECONDS).join()).isEqualTo(3);
        assertThat(broker.sent).containsExactly(1L, 2L, 3L);
    }

    @Test
    void aMessageTheBrokerDidNotTakeIsNeverOvertakenByOneWithItsKey() {
        CompletableFuture<Void> first = broker.holds(1);
        waiting(record(1, ORDER_A), record(2, ORDER_B), record(3, ORDER_A));

        CompletableFuture<Integer> run = CompletableFuture.supplyAsync(relay::publishBatch);
        await().atMost(5, TimeUnit.SECONDS).until(() -> broker.sent.size() == 2);
        first.completeExceptionally(new OutboxPublishException("not acknowledged", null));

        assertThat(run.orTimeout(5, TimeUnit.SECONDS).join()).isEqualTo(1);
        assertThat(broker.sent).as("order A's second message is not sent").containsExactly(1L, 2L);
        assertThat(marked).as("what the other order got through counts").containsExactly(2L);
        assertThat(count("outbox.events.published")).isEqualTo(1.0);
        assertThat(count("outbox.publish.failures")).isEqualTo(1.0);
    }

    @Test
    void triesNoOthersWhenSendingItselfFails() {
        broker.holds(1).completeExceptionally(new OutboxPublishException("no broker", null));
        waiting(record(1, ORDER_A), record(2, ORDER_B));

        assertThat(relay.publishBatch()).isZero();

        assertThat(broker.sent).containsExactly(1L);
        assertThat(marked).isEmpty();
        assertThat(count("outbox.publish.failures")).isEqualTo(1.0);
    }

    @Test
    void doesNothingWhenTheOutboxIsEmpty() {
        waiting();

        assertThat(relay.publishBatch()).isZero();

        verify(repository).findUnpublished(BATCH_SIZE);
        verify(repository, never()).markPublished(anyList(), any(OffsetDateTime.class));
    }

    @Test
    void goesOnAtOnceAfterAFullBatchAndStopsAfterOneThatIsNot() {
        when(transactions.execute(any())).thenReturn(BATCH_SIZE, BATCH_SIZE, 1);

        relay.poll();

        verify(transactions, org.mockito.Mockito.times(3)).execute(any());
    }

    private void waiting(OutboxRecord... records) {
        when(repository.findUnpublished(BATCH_SIZE)).thenReturn(List.of(records));
    }

    private double count(String name) {
        return meters.counter(name).count();
    }

    private static OutboxRecord record(long id, UUID key) {
        return new OutboxRecord(id, UUID.randomUUID(), key, "payment.events", "PaymentCreated", "{}", null, OffsetDateTime.now());
    }

    /** Acknowledges at once, except what a test holds back. */
    private static class Broker implements OutboxPublisher {

        private final List<Long> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final Map<Long, CompletableFuture<Void>> held = new HashMap<>();

        CompletableFuture<Void> holds(long id) {
            return held.computeIfAbsent(id, any -> new CompletableFuture<>());
        }

        @Override
        public CompletableFuture<Void> publish(OutboxRecord record) {
            sent.add(record.id());
            return held.getOrDefault(record.id(), CompletableFuture.completedFuture(null));
        }
    }
}
