package com.example.messaging.outbox;

import com.example.messaging.support.PostgresTestConfig;
import com.example.messaging.testapp.MessagingTestApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = MessagingTestApplication.class,
        properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class OutboxRepositoryTest {

    private static final OffsetDateTime NOW = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS);

    @Autowired
    private OutboxRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE outbox_events");
    }

    @Test
    void unpublishedEventsComeBackOldestFirstAndHonourTheLimit() {
        UUID published = insert("t", NOW.minusMinutes(10));
        UUID first = insert("t", NOW.minusMinutes(3));
        UUID second = insert("t", NOW.minusMinutes(2));
        insert("t", NOW.minusMinutes(1));
        markPublished(published, NOW.minusMinutes(9));

        List<OutboxRecord> page = repository.findUnpublished(2);

        assertThat(page).extracting(OutboxRecord::eventId).containsExactly(first, second);
    }

    @Test
    void recordsCarryTheirTopicKeyAndType() {
        UUID key = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        repository.insert(eventId, key, "inventory.commands", "ReserveStock", "{\"a\":1}", null, NOW);

        OutboxRecord record = repository.findUnpublished(10).get(0);

        assertThat(record.eventId()).isEqualTo(eventId);
        assertThat(record.key()).isEqualTo(key);
        assertThat(record.topic()).isEqualTo("inventory.commands");
        assertThat(record.eventType()).isEqualTo("ReserveStock");
        assertThat(record.payload()).isEqualTo("{\"a\":1}");
        assertThat(record.createdAt()).isEqualTo(NOW);
    }

    @Test
    void markingAnEventPublishedTakesItOutOfTheQueue() {
        UUID eventId = insert("t", NOW);
        long id = repository.findUnpublished(1).get(0).id();

        repository.markPublished(List.of(id), NOW);

        assertThat(repository.findUnpublished(10)).isEmpty();
        assertThat(repository.countPending()).isZero();
        assertThat(eventId).isNotNull();
    }

    @Test
    void purgeRemovesOnlyPublishedEventsOlderThanTheCutoff() {
        UUID oldPublished = insert("t", NOW.minusDays(3));
        UUID recentPublished = insert("t", NOW.minusMinutes(5));
        UUID oldButUnpublished = insert("t", NOW.minusDays(3));
        markPublished(oldPublished, NOW.minusDays(2));
        markPublished(recentPublished, NOW.minusMinutes(4));

        int deleted = repository.deletePublishedBefore(NOW.minusDays(1));

        assertThat(deleted).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT event_id FROM outbox_events", UUID.class))
                .containsExactlyInAnyOrder(recentPublished, oldButUnpublished);
    }

    @Test
    void oldestPendingTimestampIgnoresPublishedEvents() {
        UUID published = insert("t", NOW.minusHours(5));
        insert("t", NOW.minusHours(2));
        insert("t", NOW.minusHours(1));
        markPublished(published, NOW.minusHours(4));

        assertThat(repository.oldestPendingCreatedAt()).isEqualTo(NOW.minusHours(2));
    }

    @Test
    void oldestPendingTimestampIsNullWhenNothingIsWaiting() {
        assertThat(repository.oldestPendingCreatedAt()).isNull();
    }

    @Test
    void theRelayLockIsExclusiveAcrossTransactionsAndReleasedAtCommit() throws Exception {
        long key = UUID.randomUUID().getMostSignificantBits();
        ExecutorService otherInstance = Executors.newSingleThreadExecutor();
        try {
            Boolean holderGotIt = new TransactionTemplate(transactionManager).execute(holder -> {
                boolean first = repository.tryAdvisoryLock(key);
                assertThat(tryLockInAnotherTransaction(otherInstance, key))
                        .as("a second relay while the first holds the lock").isFalse();
                return first;
            });
            assertThat(holderGotIt).isTrue();

            assertThat(tryLockInAnotherTransaction(otherInstance, key))
                    .as("the lock is released when the holder's transaction ends")
                    .isTrue();
        } finally {
            otherInstance.shutdownNow();
        }
    }

    private Boolean tryLockInAnotherTransaction(ExecutorService executor, long key) {
        try {
            return executor.submit(() -> new TransactionTemplate(transactionManager)
                    .execute(status -> repository.tryAdvisoryLock(key))).get();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private UUID insert(String topic, OffsetDateTime createdAt) {
        UUID eventId = UUID.randomUUID();
        repository.insert(eventId, UUID.randomUUID(), topic, "Test", "{}", null, createdAt);
        return eventId;
    }

    private void markPublished(UUID eventId, OffsetDateTime when) {
        jdbc.update("UPDATE outbox_events SET published_at = ? WHERE event_id = ?", when, eventId);
    }
}
