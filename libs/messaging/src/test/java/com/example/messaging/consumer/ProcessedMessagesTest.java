package com.example.messaging.consumer;

import com.example.messaging.support.PostgresTestConfig;
import com.example.messaging.testapp.MessagingTestApplication;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(classes = MessagingTestApplication.class,
        properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class ProcessedMessagesTest {

    @Autowired
    private ProcessedMessages processed;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void theFirstClaimWinsAndLaterOnesDoNot() {
        UUID id = UUID.randomUUID();

        Boolean first = inTransaction(() -> processed.claim(id));
        Boolean second = inTransaction(() -> processed.claim(id));

        assertThat(first).isTrue();
        assertThat(second).isFalse();
    }

    @Test
    void manyConcurrentDeliveriesOfOneMessageAreClaimedOnce() throws Exception {
        UUID id = UUID.randomUUID();
        int callers = 20;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            CountDownLatch ready = new CountDownLatch(callers);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return inTransaction(() -> processed.claim(id));
                }));
            }
            ready.await();
            go.countDown();
            int claimed = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(60, TimeUnit.SECONDS)) {
                    claimed++;
                }
            }
            assertThat(claimed).as("exactly one consumer applies the message").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aClaimRollsBackWithAFailedEffectSoARetryCanStillApplyTheMessage() {
        UUID id = UUID.randomUUID();

        assertThatThrownBy(() -> inTransaction(() -> {
            processed.claim(id);
            throw new IllegalStateException("the effect failed");
        })).hasMessageContaining("effect failed");

        assertThat(inTransaction(() -> processed.claim(id)))
                .as("the failed attempt left no trace")
                .isTrue();
    }

    @Test
    void refusesToClaimOutsideTheTransactionOfTheEffect() {
        assertThatThrownBy(() -> processed.claim(UUID.randomUUID()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void purgesOnlyRecordsOlderThanTheCutoff() {
        UUID old = UUID.randomUUID();
        UUID recent = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        jdbc.update("INSERT INTO processed_events (event_id, processed_at) VALUES (?, ?)", old, now.minusDays(10));
        jdbc.update("INSERT INTO processed_events (event_id, processed_at) VALUES (?, ?)", recent, now.minusHours(1));

        processed.purgeBefore(now.minusDays(7));

        assertThat(jdbc.queryForList("SELECT event_id FROM processed_events WHERE event_id IN (?, ?)", UUID.class, old, recent))
                .containsExactly(recent);
    }

    private <T> T inTransaction(java.util.function.Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> work.get());
    }
}
