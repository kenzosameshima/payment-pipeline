package com.example.orders.saga;

import com.example.httpsecurity.Caller;
import com.example.orders.api.CreateOrderRequest;
import com.example.orders.api.CreateOrderRequest.ItemRequest;
import com.example.orders.order.Order;
import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.support.Events;
import com.example.orders.support.PostgresTestConfig;
import com.example.orders.support.Prices;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the saga does when a participant never answers. The scan is called directly and deadlines are moved into the
 * past by hand, so no test waits for a clock. Two retries before giving up (saga.max-retries=2), so an unconfirmed
 * step is attempted three times in all.
 */
@SpringBootTest(properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false",
        "saga.max-retries=2"
})
@Import(PostgresTestConfig.class)
class OrderSagaTimeoutTest {

    @Autowired
    private OrderService orders;

    @Autowired
    private OrderSaga saga;

    @Autowired
    private OrderRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setPrices() {
        Prices.set(jdbc, "WIDGET-1", "USD", "50.25");
        Prices.set(jdbc, "GADGET-9", "USD", "25");
    }

    // ---- steps that are undone ---------------------------------------------------------------------------------------

    @Test
    void aPaymentThatIsNeverAnsweredIsVoidedInCaseItWasAuthorizedAfterAll() {
        UUID orderId = placed();

        overdue(orderId);
        saga.expireOverdue();

        Order cancelling = order(orderId);
        assertThat(cancelling.status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(cancelling.failureReason()).isEqualTo("Payment authorization timed out");
        assertThat(cancelling.voidPaymentPending()).isTrue();
        assertThat(cancelling.releaseStockPending()).as("stock was never asked for").isFalse();
        assertThat(commands(orderId)).containsExactly("AuthorizePayment", "VoidPayment");

        // The authorization turns up late. The saga has moved on, so it must not restart anything.
        assertThat(saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()))).isEqualTo(OrderSaga.Outcome.IGNORED_STALE);
        saga.on(Events.paymentVoided(orderId));

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(commands(orderId)).doesNotContain("ReserveStock");
    }

    @Test
    void aStockReservationThatIsNeverAnsweredIsUndoneOnBothSides() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));

        overdue(orderId);
        saga.expireOverdue();

        Order cancelling = order(orderId);
        assertThat(cancelling.status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(cancelling.failureReason()).isEqualTo("Stock reservation timed out");
        assertThat(cancelling.voidPaymentPending() && cancelling.releaseStockPending())
                .as("the reservation may have happened, so release as well as void").isTrue();
        assertThat(commands(orderId)).containsExactly("AuthorizePayment", "ReserveStock", "VoidPayment", "ReleaseStock");

        saga.on(Events.stockReleased(orderId));
        saga.on(Events.paymentVoided(orderId));

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void aCancellationRetriesOnlyTheStepsThatAreStillUnconfirmed() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        overdue(orderId);
        saga.expireOverdue();
        saga.on(Events.paymentVoided(orderId));

        overdue(orderId);
        saga.expireOverdue();

        Order retrying = order(orderId);
        assertThat(retrying.status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(retrying.attempts()).isEqualTo(1);
        assertThat(commands(orderId)).as("the void was confirmed, so only the release is sent again")
                .containsExactly("AuthorizePayment", "ReserveStock", "VoidPayment", "ReleaseStock", "ReleaseStock");

        saga.on(Events.stockReleased(orderId));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void aCancellationThatIsNeverConfirmedNeedsAPersonButHealsWhenTheConfirmationsArrive() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        overdue(orderId);
        saga.expireOverdue();
        for (int retry = 0; retry < 2; retry++) {
            overdue(orderId);
            saga.expireOverdue();
        }
        assertThat(order(orderId).status()).as("two retries are allowed").isEqualTo(OrderStatus.CANCELLING);

        overdue(orderId);
        saga.expireOverdue();

        Order stuck = order(orderId);
        assertThat(stuck.status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(stuck.failureReason()).contains("Stock reservation timed out")
                .contains("not confirmed after 3 attempts").contains("payment void, stock release");
        assertThat(stuck.deadlineAt()).isNull();

        // Slow, not lost: the confirmations arrive after the saga gave up.
        saga.on(Events.paymentVoided(orderId));
        assertThat(order(orderId).status()).as("one of two confirmed").isEqualTo(OrderStatus.NEEDS_ATTENTION);
        saga.on(Events.stockReleased(orderId));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    // ---- the settlement is never undone ---------------------------------------------------------------------------

    @Test
    void aSettlementThatIsNotAnsweredIsRetriedNeverUndone() {
        UUID orderId = settling();

        overdue(orderId);
        saga.expireOverdue();
        overdue(orderId);
        saga.expireOverdue();

        Order retrying = order(orderId);
        assertThat(retrying.status()).isEqualTo(OrderStatus.AWAITING_SETTLEMENT);
        assertThat(retrying.attempts()).isEqualTo(2);
        assertThat(retrying.deadlineAt()).as("a new wait is running").isAfter(OffsetDateTime.now());
        assertThat(commands(orderId)).as("the same command again, with a new id each time, and no compensation")
                .containsExactly("AuthorizePayment", "ReserveStock", "SettlePayment", "SettlePayment", "SettlePayment");
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT event_id) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'SettlePayment'",
                Long.class, orderId)).isEqualTo(3L);

        saga.on(Events.paymentSettled(orderId, order(orderId).paymentId()));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void aSettlementThatIsNeverConfirmedNeedsAPersonInsteadOfBeingCompensatedBlindly() {
        UUID orderId = settling();

        for (int attempt = 0; attempt < 3; attempt++) {
            overdue(orderId);
            saga.expireOverdue();
        }

        Order stuck = order(orderId);
        assertThat(stuck.status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(stuck.failureReason()).contains("settlement was not confirmed after 3 attempts");
        assertThat(commands(orderId)).as("the money may have moved: nothing is voided or released")
                .containsExactly("AuthorizePayment", "ReserveStock", "SettlePayment", "SettlePayment", "SettlePayment");
    }

    @Test
    void aSettlementConfirmationThatArrivesAfterTheSagaGaveUpResolvesTheOrder() {
        UUID orderId = settling();
        for (int attempt = 0; attempt < 3; attempt++) {
            overdue(orderId);
            saga.expireOverdue();
        }
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);

        saga.on(Events.paymentSettled(orderId, order(orderId).paymentId()));

        Order confirmed = order(orderId);
        assertThat(confirmed.status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(confirmed.failureReason()).as("the problem has resolved itself").isNull();
    }

    @Test
    void aSettlementConfirmationDoesNotRevivateAnOrderThatIsBeingCancelled() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        saga.on(Events.stockReservationFailed(orderId, "Insufficient stock"));

        saga.on(Events.paymentSettled(orderId, order(orderId).paymentId()));

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
    }

    // ---- what the scan leaves alone ---------------------------------------------------------------------------------

    @Test
    void ordersThatAreNotOverdueAreLeftAlone() {
        UUID orderId = placed();

        saga.expireOverdue();

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        assertThat(commands(orderId)).containsExactly("AuthorizePayment");
    }

    @Test
    void finishedOrdersAreNeverTimedOutWhateverTheirDeadlineSays() {
        UUID confirmed = settling();
        saga.on(Events.paymentSettled(confirmed, order(confirmed).paymentId()));
        UUID rejected = placed();
        saga.on(Events.paymentDeclined(rejected, "no"));
        jdbc.update("UPDATE orders SET deadline_at = ? WHERE id IN (?, ?)", OffsetDateTime.now().minusMinutes(5), confirmed, rejected);

        saga.expireOverdue();

        assertThat(order(confirmed).status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(order(rejected).status()).isEqualTo(OrderStatus.REJECTED);
        assertThat(commands(confirmed)).hasSize(3);
    }

    @Test
    void severalScansAtOnceHandleEveryOverdueOrderExactlyOnce() throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            UUID id = placed();
            ids.add(id);
            overdue(id);
        }

        int scanners = 4;
        ExecutorService pool = Executors.newFixedThreadPool(scanners);
        try {
            CountDownLatch ready = new CountDownLatch(scanners);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < scanners; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return saga.expireOverdue();
                }));
            }
            ready.await();
            go.countDown();
            for (Future<Integer> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        for (UUID id : ids) {
            assertThat(order(id).status()).isEqualTo(OrderStatus.CANCELLING);
            assertThat(commands(id)).as("order " + id + " was handled once, not once per scanner")
                    .containsExactly("AuthorizePayment", "VoidPayment");
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private UUID placed() {
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new ItemRequest("WIDGET-1", 2), new ItemRequest("GADGET-9", 1)), new BigDecimal("125.50"), "USD");
        return orders.place(new Caller("alice", Set.of()), request, "key-" + UUID.randomUUID()).id();
    }

    /** An order that has been paid for and stocked, and is waiting for its settlement. */
    private UUID settling() {
        UUID orderId = placed();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        saga.on(Events.stockReserved(orderId));
        return orderId;
    }

    private void overdue(UUID orderId) {
        jdbc.update("UPDATE orders SET deadline_at = ? WHERE id = ? AND deadline_at IS NOT NULL", OffsetDateTime.now().minusSeconds(5), orderId);
    }

    private Order order(UUID id) {
        return repository.findById(id).orElseThrow();
    }

    private List<String> commands(UUID orderId) {
        return jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY id", String.class, orderId);
    }
}
