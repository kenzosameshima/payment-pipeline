package com.example.inventory.commands;

import com.example.inventory.commands.InventoryCommandHandler.Outcome;
import com.example.inventory.stock.InventoryRepository;
import com.example.inventory.stock.Item;
import com.example.inventory.stock.ReservationStatus;
import com.example.inventory.stock.StockLevel;
import com.example.inventory.support.Commands;
import com.example.inventory.support.PostgresTestConfig;
import com.example.messaging.MessagingTime;
import com.example.messaging.outbox.OutboxWriter;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static com.example.inventory.support.Commands.item;
import static com.example.inventory.support.Commands.sku;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

/**
 * The command handler against a real PostgreSQL, with the relay and the Kafka listener off so every row stays
 * where it can be inspected. Tests share the database, so each uses its own order ids and SKUs.
 */
@SpringBootTest(properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class InventoryCommandHandlerTest {

    @Autowired
    private InventoryCommandHandler handler;

    @Autowired
    private InventoryRepository inventory;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private OutboxWriter outbox;

    // ---- reserving -------------------------------------------------------------------------------------------

    @Test
    void reservesEveryItemAndMovesTheStockFromAvailableToReserved() {
        String a = stocked("A", 10);
        String b = stocked("B", 5);
        UUID orderId = UUID.randomUUID();

        Outcome outcome = handler.handle(Commands.reserve(orderId, item(a, 3), item(b, 2)));

        assertThat(outcome).isEqualTo(Outcome.RESERVED);
        assertThat(level(a)).isEqualTo(new StockLevel(a, 7, 3));
        assertThat(level(b)).isEqualTo(new StockLevel(b, 3, 2));
        assertThat(inventory.findReservation(orderId).orElseThrow().status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(inventory.reservedItems(orderId)).containsExactlyInAnyOrder(item(a, 3), item(b, 2));
        assertThat(eventTypes(orderId)).containsExactly("StockReserved");
    }

    @Test
    void reservesExactlyTheAvailableQuantity() {
        String a = stocked("A", 4);

        assertThat(handler.handle(Commands.reserve(UUID.randomUUID(), item(a, 4)))).isEqualTo(Outcome.RESERVED);

        assertThat(level(a)).isEqualTo(new StockLevel(a, 0, 4));
    }

    @Test
    void refusesTheWholeReservationWhenOneItemIsShortAndChangesNothing() {
        String plenty = stocked("PLENTY", 10);
        String scarce = stocked("SCARCE", 1);
        UUID orderId = UUID.randomUUID();

        Outcome outcome = handler.handle(Commands.reserve(orderId, item(plenty, 3), item(scarce, 2)));

        assertThat(outcome).isEqualTo(Outcome.REJECTED);
        assertThat(level(plenty)).as("all or nothing: the item that was available is untouched").isEqualTo(new StockLevel(plenty, 10, 0));
        assertThat(level(scarce)).isEqualTo(new StockLevel(scarce, 1, 0));
        assertThat(inventory.findReservation(orderId).orElseThrow().status()).isEqualTo(ReservationStatus.REJECTED);
        assertThat(eventTypes(orderId)).containsExactly("StockReservationFailed");
        String reason = JsonPath.read(lastEvent(orderId), "$.reason");
        assertThat(reason).contains(scarce + " (requested 2, available 1)").doesNotContain(plenty);
    }

    @Test
    void reportsASkuThatIsNotStockedAtAll() {
        String known = stocked("KNOWN", 5);
        String unknown = sku("UNKNOWN");
        UUID orderId = UUID.randomUUID();

        assertThat(handler.handle(Commands.reserve(orderId, item(known, 1), item(unknown, 1)))).isEqualTo(Outcome.REJECTED);

        assertThat((String) JsonPath.read(lastEvent(orderId), "$.reason")).contains(unknown + " (not stocked)");
        assertThat(level(known)).isEqualTo(new StockLevel(known, 5, 0));
    }

    @Test
    void answersAnOrderWhoseShortagesAreTooManyToListInFull() {
        UUID orderId = UUID.randomUUID();
        Item[] unknown = IntStream.range(0, 100).mapToObj(i -> item(sku("UNKNOWN-" + i), 1)).toArray(Item[]::new);

        assertThat(handler.handle(Commands.reserve(orderId, unknown))).isEqualTo(Outcome.REJECTED);

        assertThat(eventTypes(orderId)).containsExactly("StockReservationFailed");
        assertThat((String) JsonPath.read(lastEvent(orderId), "$.reason"))
                .startsWith("Insufficient stock: ").endsWith("…").hasSize(500);
    }

    // ---- exactly once ------------------------------------------------------------------------------------------

    @Test
    void aRedeliveredCommandIsAppliedOnce() {
        String a = stocked("A", 10);
        UUID orderId = UUID.randomUUID();
        InventoryCommand command = Commands.reserve(orderId, item(a, 4));

        Outcome first = handler.handle(command);
        Outcome second = handler.handle(command);

        assertThat(List.of(first, second)).containsExactly(Outcome.RESERVED, Outcome.DUPLICATE);
        assertThat(level(a)).as("held once, not twice").isEqualTo(new StockLevel(a, 6, 4));
        assertThat(eventTypes(orderId)).hasSize(1);
    }

    @Test
    void aSecondReservationForTheSameOrderIsIgnored() {
        String a = stocked("A", 10);
        UUID orderId = UUID.randomUUID();
        handler.handle(Commands.reserve(orderId, item(a, 4)));

        Outcome outcome = handler.handle(Commands.reserve(orderId, item(a, 4)));

        assertThat(outcome).as("a different command id, but the order already has its answer").isEqualTo(Outcome.ALREADY_DONE);
        assertThat(level(a)).isEqualTo(new StockLevel(a, 6, 4));
    }

    @Test
    void manyConcurrentDeliveriesOfOneCommandApplyItOnce() throws Exception {
        String a = stocked("A", 100);
        InventoryCommand command = Commands.reserve(UUID.randomUUID(), item(a, 7));

        List<Outcome> outcomes = inParallel(20, () -> handler.handle(command));

        assertThat(outcomes).filteredOn(o -> o == Outcome.RESERVED).as("exactly one consumer applies it").hasSize(1);
        assertThat(outcomes).filteredOn(o -> o == Outcome.DUPLICATE).hasSize(19);
        assertThat(level(a)).isEqualTo(new StockLevel(a, 93, 7));
    }

    @Test
    void aFailureAfterTheClaimReleasesTheCommandSoARetryCanApplyIt() {
        String a = stocked("A", 10);
        UUID orderId = UUID.randomUUID();
        InventoryCommand command = Commands.reserve(orderId, item(a, 2));
        // The event cannot be written the first time. Stub the spy behind the transactional proxy.
        OutboxWriter spy = AopTestUtils.getUltimateTargetObject(outbox);
        doThrow(new IllegalStateException("outbox unavailable")).doCallRealMethod()
                .when(spy).record(any(), any(), any(), any(), any());

        assertThatThrownBy(() -> handler.handle(command)).hasMessageContaining("outbox unavailable");

        assertThat(level(a)).as("the failed attempt left the stock alone").isEqualTo(new StockLevel(a, 10, 0));
        assertThat(inventory.findReservation(orderId)).isEmpty();
        assertThat(handler.handle(command)).as("the claim rolled back with it").isEqualTo(Outcome.RESERVED);
        assertThat(level(a)).isEqualTo(new StockLevel(a, 8, 2));
    }

    // ---- never oversell --------------------------------------------------------------------------------------

    @Test
    void neverSellsMoreThanIsInStockWhenManyOrdersCompeteForIt() throws Exception {
        String scarce = stocked("SCARCE", 10);

        List<Outcome> outcomes = inParallel(30, () -> handler.handle(Commands.reserve(UUID.randomUUID(), item(scarce, 1))));

        assertThat(outcomes).filteredOn(o -> o == Outcome.RESERVED).as("exactly as many as there is stock").hasSize(10);
        assertThat(outcomes).filteredOn(o -> o == Outcome.REJECTED).hasSize(20);
        assertThat(level(scarce)).isEqualTo(new StockLevel(scarce, 0, 10));
    }

    @Test
    void ordersThatTouchTheSameSkusInOppositeOrdersDoNotDeadlock() throws Exception {
        String a = stocked("A", 1000);
        String b = stocked("B", 1000);
        int[] counter = {0};

        List<Outcome> outcomes = inParallel(40, () -> {
            boolean flip;
            synchronized (counter) {
                flip = counter[0]++ % 2 == 0;
            }
            // Built by hand, not through the parser, so the items really are in opposite orders.
            Item[] items = flip ? new Item[]{item(a, 1), item(b, 1)} : new Item[]{item(b, 1), item(a, 1)};
            return handler.handle(Commands.reserve(UUID.randomUUID(), items));
        });

        assertThat(outcomes).containsOnly(Outcome.RESERVED);
        assertThat(level(a)).isEqualTo(new StockLevel(a, 960, 40));
        assertThat(level(b)).isEqualTo(new StockLevel(b, 960, 40));
    }

    @Test
    void theDatabaseItselfRefusesANegativeStockLevel() {
        String a = stocked("A", 1);

        assertThatThrownBy(() -> jdbc.update("UPDATE stock SET available = -1 WHERE sku = ?", a))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // ---- releasing -------------------------------------------------------------------------------------------

    @Test
    void releaseGivesTheStockBackAndAcknowledges() {
        String a = stocked("A", 10);
        UUID orderId = UUID.randomUUID();
        handler.handle(Commands.reserve(orderId, item(a, 4)));

        Outcome outcome = handler.handle(Commands.release(orderId));

        assertThat(outcome).isEqualTo(Outcome.RELEASED);
        assertThat(level(a)).isEqualTo(new StockLevel(a, 10, 0));
        assertThat(inventory.findReservation(orderId).orElseThrow().status()).isEqualTo(ReservationStatus.RELEASED);
        assertThat(eventTypes(orderId)).containsExactly("StockReserved", "StockReleased");
        assertThat((List<?>) JsonPath.read(lastEvent(orderId), "$.items")).hasSize(1);
    }

    @Test
    void releasingTwiceGivesTheStockBackOnceButAcknowledgesBoth() {
        String a = stocked("A", 10);
        UUID orderId = UUID.randomUUID();
        handler.handle(Commands.reserve(orderId, item(a, 4)));
        handler.handle(Commands.release(orderId));

        Outcome outcome = handler.handle(Commands.release(orderId));

        assertThat(outcome).isEqualTo(Outcome.ALREADY_DONE);
        assertThat(level(a)).isEqualTo(new StockLevel(a, 10, 0));
        assertThat(eventTypes(orderId)).as("a sender that retried hears the outcome again")
                .containsExactly("StockReserved", "StockReleased", "StockReleased");
        assertThat((java.util.List<?>) JsonPath.read(lastEvent(orderId), "$.items")).hasSize(1);
    }

    @Test
    void releasingBeforeAnyReservationLeavesATombstoneThatStopsALateReservation() {
        String a = stocked("A", 10);
        UUID orderId = UUID.randomUUID();

        Outcome release = handler.handle(Commands.release(orderId));
        Outcome lateReserve = handler.handle(Commands.reserve(orderId, item(a, 3)));

        assertThat(release).as("the canceller still gets its acknowledgement").isEqualTo(Outcome.RELEASED);
        assertThat(eventTypes(orderId)).containsExactly("StockReleased");
        assertThat(lateReserve).isEqualTo(Outcome.ALREADY_DONE);
        assertThat(level(a)).as("the cancelled order never held stock").isEqualTo(new StockLevel(a, 10, 0));
    }

    @Test
    void releasingARejectedReservationAcknowledgesWithoutTouchingStock() {
        String a = stocked("A", 1);
        UUID orderId = UUID.randomUUID();
        handler.handle(Commands.reserve(orderId, item(a, 5)));

        Outcome outcome = handler.handle(Commands.release(orderId));

        assertThat(outcome).isEqualTo(Outcome.RELEASED);
        assertThat(level(a)).isEqualTo(new StockLevel(a, 1, 0));
        assertThat(eventTypes(orderId)).containsExactly("StockReservationFailed", "StockReleased");
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private String stocked(String name, int available) {
        String sku = sku(name);
        inventory.setAvailable(sku, available, "olga", MessagingTime.now());
        return sku;
    }

    private StockLevel level(String sku) {
        return inventory.findStock(sku).orElseThrow();
    }

    private List<String> eventTypes(UUID orderId) {
        return jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY id", String.class, orderId);
    }

    private String lastEvent(UUID orderId) {
        List<String> payloads = jdbc.queryForList("SELECT payload FROM outbox_events WHERE aggregate_id = ? ORDER BY id", String.class, orderId);
        return payloads.get(payloads.size() - 1);
    }

    /** Releases all callers at the same instant to maximise contention. */
    private <T> List<T> inParallel(int callers, Callable<T> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            CountDownLatch ready = new CountDownLatch(callers);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return call.call();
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
