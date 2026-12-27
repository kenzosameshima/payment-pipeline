package com.example.ledger.ledger;

import com.example.ledger.event.PaymentEvent;
import com.example.ledger.ledger.LedgerService.Outcome;
import com.example.ledger.support.Events;
import com.example.ledger.support.PostgresTestConfig;
import com.example.messaging.consumer.ProcessedMessages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The ledger against a real PostgreSQL, with the Kafka listener switched off. Tests share the
 * database, so each uses its own random currency and its own payments.
 */
@SpringBootTest(properties = "spring.kafka.listener.auto-startup=false")
@Import(PostgresTestConfig.class)
class LedgerServiceTest {

    @Autowired
    private LedgerService ledger;

    @Autowired
    private LedgerRepository repository;

    @Autowired
    private ProcessedMessages processedMessages;

    @Autowired
    private JdbcTemplate jdbc;

    /** Whatever a test did, also at the same time or in vain: the books balance, and the totals are those of the journal. */
    @AfterEach
    void theBooksBalance() {
        Map<String, BigDecimal> sums = repository.accountBalances().stream()
                .collect(Collectors.toMap(AccountBalance::currency, AccountBalance::balance, BigDecimal::add));
        assertThat(sums.values()).as("the sum of all postings per currency").allSatisfy(sum -> assertThat(sum).isZero());
        assertThat(repository.checkBalances()).allSatisfy(check -> {
            assertThat(check.total()).as("total in %s", check.currency()).isEqualByComparingTo(check.entriesTotal());
            assertThat(check.entries()).as("entries in %s", check.currency()).isEqualTo(check.entriesCount());
        });
    }

    @Test
    void appliesASettlementToTheBalance() {
        String currency = Events.randomCurrency();
        PaymentEvent event = Events.settled(UUID.randomUUID(), UUID.randomUUID(), "125.5000", currency);

        assertThat(ledger.handle(event)).isEqualTo(Outcome.APPLIED);

        assertThat(balance(currency).total()).isEqualByComparingTo("125.5");
        assertThat(balance(currency).entries()).isEqualTo(1);
    }

    @Test
    void ignoresEventsThatAreNotSettlements() {
        String currency = Events.randomCurrency();
        UUID eventId = UUID.randomUUID();
        PaymentEvent created = Events.event(eventId, "PaymentCreated", UUID.randomUUID(), "50", currency);

        assertThat(ledger.handle(created)).isEqualTo(Outcome.IGNORED);

        assertThat(balanceOrNull(currency)).isNull();
        assertThat(processedCount(eventId)).as("an ignored event leaves no trace").isZero();
    }

    @Test
    void countsADuplicateEventOnce() {
        String currency = Events.randomCurrency();
        PaymentEvent event = Events.settled(UUID.randomUUID(), UUID.randomUUID(), "40", currency);

        Outcome first = ledger.handle(event);
        Outcome second = ledger.handle(event);
        Outcome third = ledger.handle(event);

        assertThat(List.of(first, second, third)).containsExactly(Outcome.APPLIED, Outcome.DUPLICATE, Outcome.DUPLICATE);
        assertThat(balance(currency).total()).isEqualByComparingTo("40");
        assertThat(balance(currency).entries()).isEqualTo(1);
        assertThat(processedCount(event.eventId())).isEqualTo(1);
    }

    @Test
    void sumsDifferentPaymentsInTheSameCurrency() {
        String currency = Events.randomCurrency();

        ledger.handle(Events.settled(UUID.randomUUID(), UUID.randomUUID(), "10.25", currency));
        ledger.handle(Events.settled(UUID.randomUUID(), UUID.randomUUID(), "20.50", currency));
        ledger.handle(Events.settled(UUID.randomUUID(), UUID.randomUUID(), "0.25", currency));

        assertThat(balance(currency).total()).isEqualByComparingTo("31.00");
        assertThat(balance(currency).entries()).isEqualTo(3);
    }

    @Test
    void addsUpTheLargestPaymentsThereCanBe() {
        String currency = Events.randomCurrency();

        ledger.handle(Events.settled(UUID.randomUUID(), UUID.randomUUID(), "999999999999999.9999", currency));
        ledger.handle(Events.settled(UUID.randomUUID(), UUID.randomUUID(), "999999999999999.9999", currency));

        assertThat(balance(currency).total()).isEqualByComparingTo("1999999999999999.9998");
    }

    @Test
    void appliesAnEventOnceWhenManyConsumersReceiveItAtTheSameTime() throws Exception {
        String currency = Events.randomCurrency();
        PaymentEvent event = Events.settled(UUID.randomUUID(), UUID.randomUUID(), "75", currency);

        List<Outcome> outcomes = inParallel(20, i -> ledger.handle(event));

        assertThat(outcomes).filteredOn(o -> o == Outcome.APPLIED).as("exactly one consumer applies it").hasSize(1);
        assertThat(outcomes).filteredOn(o -> o == Outcome.DUPLICATE).hasSize(19);
        assertThat(balance(currency).total()).isEqualByComparingTo("75");
        assertThat(balance(currency).entries()).isEqualTo(1);
    }

    @Test
    void addsUpConcurrentSettlementsWithoutLosingAnUpdate() throws Exception {
        String currency = Events.randomCurrency();

        List<Outcome> outcomes = inParallel(30, i ->
                ledger.handle(Events.settled(UUID.randomUUID(), UUID.randomUUID(), "2", currency)));

        assertThat(outcomes).containsOnly(Outcome.APPLIED);
        assertThat(balance(currency).total()).as("an atomic increment, not read-modify-write").isEqualByComparingTo("60");
        assertThat(balance(currency).entries()).isEqualTo(30);
    }

    @Test
    void doesNotCountASecondSettlementEventForTheSamePayment() {
        String currency = Events.randomCurrency();
        UUID paymentId = UUID.randomUUID();

        Outcome first = ledger.handle(Events.settled(UUID.randomUUID(), paymentId, "100", currency));
        Outcome second = ledger.handle(Events.settled(UUID.randomUUID(), paymentId, "100", currency));

        assertThat(first).isEqualTo(Outcome.APPLIED);
        assertThat(second).as("a different event id for a payment that is already settled").isEqualTo(Outcome.ALREADY_SETTLED);
        assertThat(balance(currency).total()).isEqualByComparingTo("100");
        assertThat(balance(currency).entries()).isEqualTo(1);
    }

    @Test
    void aRefundTakesTheSettledAmountBackAndKeepsTheSettlement() {
        String currency = Events.randomCurrency();
        UUID paymentId = UUID.randomUUID();
        ledger.handle(Events.settled(UUID.randomUUID(), paymentId, "125.5000", currency));
        ledger.handle(Events.settled(UUID.randomUUID(), UUID.randomUUID(), "10", currency));

        assertThat(ledger.handle(Events.refunded(UUID.randomUUID(), paymentId, "125.5000", currency))).isEqualTo(Outcome.APPLIED);

        assertThat(balance(currency).total()).as("what the provider still owes").isEqualByComparingTo("10");
        assertThat(balance(currency).entries()).as("two settlements and a refund").isEqualTo(3);
        assertThat(accounts(currency)).containsExactlyInAnyOrder("PROVIDER_RECEIVABLE 10.0000", "SALES -135.5000", "REFUNDS 125.5000");
    }

    @Test
    void countsARefundOnceHoweverOftenItArrives() throws Exception {
        String currency = Events.randomCurrency();
        UUID paymentId = UUID.randomUUID();
        ledger.handle(Events.settled(UUID.randomUUID(), paymentId, "75", currency));
        PaymentEvent refund = Events.refunded(UUID.randomUUID(), paymentId, "75", currency);

        List<Outcome> outcomes = inParallel(20, i -> ledger.handle(refund));

        assertThat(outcomes).filteredOn(o -> o == Outcome.APPLIED).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o == Outcome.DUPLICATE).hasSize(19);
        assertThat(ledger.handle(Events.refunded(UUID.randomUUID(), paymentId, "75", currency)))
                .as("a different event id for a payment that is already refunded").isEqualTo(Outcome.ALREADY_REFUNDED);
        assertThat(balance(currency).total()).isEqualByComparingTo("0");
        assertThat(balance(currency).entries()).isEqualTo(2);
    }

    /** Not lost and not guessed at: the settlement was dead-lettered, and is counted when it is published again. */
    @Test
    void aRefundWhoseSettlementIsMissingIsStillRecorded() {
        String currency = Events.randomCurrency();
        UUID paymentId = UUID.randomUUID();

        assertThat(ledger.handle(Events.refunded(UUID.randomUUID(), paymentId, "8", currency))).isEqualTo(Outcome.APPLIED);
        assertThat(balance(currency).total()).isEqualByComparingTo("-8");

        assertThat(ledger.handle(Events.settled(UUID.randomUUID(), paymentId, "8", currency))).isEqualTo(Outcome.APPLIED);
        assertThat(balance(currency).total()).isEqualByComparingTo("0");
    }

    @Test
    void releasesTheEventWhenApplyingItFails() {
        UUID eventId = UUID.randomUUID();
        UUID paymentId = UUID.randomUUID();
        // A four-letter currency violates VARCHAR(3) when the entry is written, after the event is claimed.
        PaymentEvent failing = Events.settled(eventId, paymentId, "10", "USDX");

        assertThatThrownBy(() -> ledger.handle(failing)).isInstanceOf(RuntimeException.class);

        assertThat(processedCount(eventId))
                .as("the claim rolled back with the failed effect, so a retry can still apply the event")
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE payment_id = ?", Long.class, paymentId))
                .isZero();
    }

    @Test
    void purgesOnlyRecordsOlderThanTheCutoff() {
        UUID old = UUID.randomUUID();
        UUID recent = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        jdbc.update("INSERT INTO processed_events (event_id, processed_at) VALUES (?, ?)", old, now.minusDays(10));
        jdbc.update("INSERT INTO processed_events (event_id, processed_at) VALUES (?, ?)", recent, now.minusHours(1));

        processedMessages.purgeBefore(now.minusDays(7));

        assertThat(processedCount(old)).isZero();
        assertThat(processedCount(recent)).isEqualTo(1);
    }

    private Balance balance(String currency) {
        Balance balance = balanceOrNull(currency);
        assertThat(balance).as("balance for " + currency).isNotNull();
        return balance;
    }

    private Balance balanceOrNull(String currency) {
        return repository.balances().stream().filter(b -> b.currency().equals(currency)).findFirst().orElse(null);
    }

    private List<String> accounts(String currency) {
        return repository.accountBalances().stream().filter(account -> account.currency().equals(currency))
                .map(account -> account.account() + " " + account.balance().toPlainString()).toList();
    }

    private long processedCount(UUID eventId) {
        return jdbc.queryForObject("SELECT count(*) FROM processed_events WHERE event_id = ?", Long.class, eventId);
    }

    private interface Call<T> {
        T run(int caller);
    }

    /** Releases all callers at the same instant to maximise contention. */
    private <T> List<T> inParallel(int callers, Call<T> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            CountDownLatch ready = new CountDownLatch(callers);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                int caller = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return call.run(caller);
                }));
            }
            ready.await();
            go.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
