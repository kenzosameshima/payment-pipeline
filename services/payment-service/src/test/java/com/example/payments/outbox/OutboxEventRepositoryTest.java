package com.example.payments.outbox;

import com.example.payments.support.PostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(PostgresTestConfig.class)
class OutboxEventRepositoryTest {

    private static final OffsetDateTime NOW = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS);

    @Autowired
    private OutboxEventRepository repository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void unpublishedEventsComeBackOldestFirstAndHonourTheLimit() {
        OutboxEvent alreadyPublished = save(NOW.minusMinutes(10), NOW.minusMinutes(9));
        OutboxEvent first = save(NOW.minusMinutes(3), null);
        OutboxEvent second = save(NOW.minusMinutes(2), null);
        save(NOW.minusMinutes(1), null);

        List<OutboxEvent> page = repository.findUnpublished(PageRequest.ofSize(2));

        assertThat(page).extracting(OutboxEvent::getId).containsExactly(first.getId(), second.getId());
        assertThat(page).doesNotContain(alreadyPublished);
    }

    @Test
    void purgeRemovesOnlyPublishedEventsOlderThanTheCutoff() {
        OutboxEvent oldPublished = save(NOW.minusDays(3), NOW.minusDays(2));
        OutboxEvent recentPublished = save(NOW.minusMinutes(5), NOW.minusMinutes(4));
        OutboxEvent oldButUnpublished = save(NOW.minusDays(3), null);

        int deleted = repository.deletePublishedBefore(NOW.minusDays(1));

        assertThat(deleted).isEqualTo(1);
        assertThat(repository.findAllById(List.of(oldPublished.getId(), recentPublished.getId(), oldButUnpublished.getId())))
                .extracting(OutboxEvent::getId)
                .containsExactlyInAnyOrder(recentPublished.getId(), oldButUnpublished.getId());
    }

    @Test
    void oldestPendingTimestampIgnoresPublishedEvents() {
        save(NOW.minusHours(5), NOW.minusHours(4));
        OutboxEvent oldestPending = save(NOW.minusHours(2), null);
        save(NOW.minusHours(1), null);

        assertThat(repository.findOldestUnpublishedCreatedAt()).isEqualTo(oldestPending.getCreatedAt());
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void theRelayLockIsExclusiveAcrossTransactionsAndReleasedAtCommit() throws Exception {
        long key = UUID.randomUUID().getMostSignificantBits();
        ExecutorService otherInstance = Executors.newSingleThreadExecutor();
        try {
            Boolean holderGotIt = new TransactionTemplate(transactionManager).execute(holder -> {
                boolean first = repository.tryAdvisoryLock(key);
                Boolean rivalGotIt = tryLockInAnotherTransaction(otherInstance, key);
                assertThat(rivalGotIt).as("a second relay while the first holds the lock").isFalse();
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

    private OutboxEvent save(OffsetDateTime createdAt, OffsetDateTime publishedAt) {
        OutboxEvent event = new OutboxEvent(UUID.randomUUID(), UUID.randomUUID(), "PaymentCreated", "{}", createdAt);
        event.markPublished(publishedAt);
        return repository.saveAndFlush(event);
    }
}
