package com.example.orders.saga;

import com.example.httpsecurity.Caller;
import com.example.orders.api.CreateOrderRequest;
import com.example.orders.api.CreateOrderRequest.ItemRequest;
import com.example.orders.order.Intervention;
import com.example.orders.order.InterventionRefusedException;
import com.example.orders.order.InterventionRepository;
import com.example.orders.order.Order;
import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.support.Events;
import com.example.orders.support.PostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * What an operator can do for an order the saga has given up on, against a real PostgreSQL. Nothing moves the order but
 * the test: the events are applied by hand, and deadlines are moved into the past instead of waited for.
 */
@SpringBootTest(properties = {
        "outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "saga.timeout-scan.enabled=false",
        "saga.max-retries=1"
})
@Import(PostgresTestConfig.class)
class OrderInterventionTest {

    @Autowired
    private OrderService orders;

    @Autowired
    private OrderSaga saga;

    @Autowired
    private OrderRepository repository;

    @Autowired
    private InterventionRepository interventions;

    @Autowired
    private JdbcTemplate jdbc;

    // ---- retry ---------------------------------------------------------------------------------------------------

    @Test
    void retryingAnUnansweredSettlementAsksForItAgainAndTheAnswerConfirmsTheOrder() {
        UUID orderId = settlementUnanswered();
        int sent = commands(orderId).size();

        saga.retry(orderId, "olga", "the payment service is back");

        Order retried = order(orderId);
        assertThat(retried.status()).isEqualTo(OrderStatus.AWAITING_SETTLEMENT);
        assertThat(retried.attempts()).as("a full set of retries again").isZero();
        assertThat(retried.deadlineAt()).as("a new wait is running").isAfter(OffsetDateTime.now());
        assertThat(commandsAfter(orderId, sent)).containsExactly("SettlePayment");

        saga.on(Events.paymentSettled(orderId, retried.paymentId()));
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(order(orderId).failureReason()).isNull();
    }

    @Test
    void retryingACancellationSendsOnlyWhatIsStillPending() {
        UUID both = cancellationUnanswered();
        UUID releaseOnly = cancellationUnanswered();
        saga.on(Events.paymentVoided(releaseOnly));
        int sent = commands(both).size();

        saga.retry(both, "olga", "both services are back");
        saga.retry(releaseOnly, "olga", "both services are back");

        assertThat(commandsAfter(both, sent)).containsExactly("VoidPayment", "ReleaseStock");
        assertThat(commandsAfter(releaseOnly, sent)).as("the void was confirmed").containsExactly("ReleaseStock");
        for (UUID orderId : List.of(both, releaseOnly)) {
            assertThat(order(orderId).status()).isEqualTo(OrderStatus.CANCELLING);
            assertThat(order(orderId).attempts()).isZero();
            assertThat(order(orderId).deadlineAt()).isAfter(OffsetDateTime.now());
        }

        saga.on(Events.stockReleased(releaseOnly));
        assertThat(order(releaseOnly).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void aRetryThatIsNotAnsweredEitherNeedsAPersonAgainWithoutRepeatingTheReason() {
        for (UUID orderId : List.of(settlementUnanswered(), cancellationUnanswered())) {
            String reason = order(orderId).failureReason();

            saga.retry(orderId, "olga", "trying again");
            timeOutUntilAttentionIsNeeded(orderId);

            assertThat(order(orderId).failureReason()).isEqualTo(reason);
            assertThat(order(orderId).deadlineAt()).isNull();
        }
    }

    @Test
    void onlyAnOrderThatNeedsAttentionCanBeRetried() {
        UUID waiting = authorized();
        int sent = commands(waiting).size();

        assertThatThrownBy(() -> saga.retry(waiting, "olga", "hurry up"))
                .isInstanceOf(InterventionRefusedException.class).hasMessageContaining("AWAITING_STOCK");

        assertThat(order(waiting).status()).isEqualTo(OrderStatus.AWAITING_STOCK);
        assertThat(commandsAfter(waiting, sent)).isEmpty();
    }

    // ---- the record ----------------------------------------------------------------------------------------------

    @Test
    void everyInterventionIsRecorded() {
        UUID orderId = cancellationUnanswered();
        saga.retry(orderId, "olga", "first try");
        timeOutUntilAttentionIsNeeded(orderId);
        saga.retry(orderId, "otto", "second try");

        List<Intervention> recorded = interventions.findByOrder(orderId);

        assertThat(recorded).extracting(Intervention::operator, Intervention::note).containsExactly(tuple("olga", "first try"), tuple("otto", "second try"));
        assertThat(recorded).allSatisfy(intervention -> {
            assertThat(intervention.action()).isEqualTo(Intervention.Action.RETRY);
            assertThat(intervention.statusBefore()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
            assertThat(intervention.statusAfter()).isEqualTo(OrderStatus.CANCELLING);
        });
        assertThat(recorded.getLast().createdAt()).isEqualTo(order(orderId).updatedAt());
    }

    @Test
    void anInterventionThatCannotBeRecordedDoesNotHappen() {
        UUID orderId = settlementUnanswered();
        int sent = commands(orderId).size();

        assertThatThrownBy(() -> saga.retry(orderId, "olga", "n".repeat(501))).isInstanceOf(DataAccessException.class);

        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
        assertThat(commandsAfter(orderId, sent)).isEmpty();
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private UUID authorized() {
        CreateOrderRequest request = new CreateOrderRequest(List.of(new ItemRequest("WIDGET-1", 2)), new BigDecimal("125.50"), "USD");
        UUID orderId = orders.place(new Caller("alice", Set.of()), request, "key-" + UUID.randomUUID()).id();
        saga.on(Events.paymentAuthorized(orderId, UUID.randomUUID()));
        return orderId;
    }

    /** Paid for and stocked, but nobody knows whether the payment was settled. */
    private UUID settlementUnanswered() {
        UUID orderId = authorized();
        saga.on(Events.stockReserved(orderId));
        timeOutUntilAttentionIsNeeded(orderId);
        return orderId;
    }

    /** The reservation was never answered, and neither was the undoing of it and of the payment. */
    private UUID cancellationUnanswered() {
        UUID orderId = authorized();
        overdue(orderId);
        saga.expireOverdue();
        timeOutUntilAttentionIsNeeded(orderId);
        return orderId;
    }

    /** One wait and one retry (saga.max-retries=1), neither answered. */
    private void timeOutUntilAttentionIsNeeded(UUID orderId) {
        for (int attempt = 0; attempt < 2; attempt++) {
            overdue(orderId);
            saga.expireOverdue();
        }
        assertThat(order(orderId).status()).isEqualTo(OrderStatus.NEEDS_ATTENTION);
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

    /** What was sent after the first {@code sent} commands. */
    private List<String> commandsAfter(UUID orderId, int sent) {
        List<String> all = commands(orderId);
        return all.subList(sent, all.size());
    }
}
