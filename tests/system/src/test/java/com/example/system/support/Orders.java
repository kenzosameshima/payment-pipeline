package com.example.system.support;

import com.fasterxml.jackson.databind.JsonNode;
import org.assertj.core.api.SoftAssertions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The orders one test placed, all for a SKU of its own, and the check that every service agrees on what became of them. */
public final class Orders {

    /** NEEDS_ATTENTION is not one: it means that the system could not finish by itself. */
    private static final Set<String> FINAL = Set.of("CONFIRMED", "CANCELLED", "REJECTED");

    private static final Logger log = LoggerFactory.getLogger(Orders.class);

    private record Placed(String id, String key, int quantity, String amount) {
    }

    private final Pipeline pipeline;
    private final String sku = "SKU-" + UUID.randomUUID();
    private final int stock;
    private final long deadLettersBefore;
    private final List<Placed> placed = new ArrayList<>();
    private final Set<String> refunded = new HashSet<>();

    public Orders(Pipeline pipeline, int stock) {
        this.pipeline = pipeline;
        this.stock = stock;
        this.deadLettersBefore = pipeline.broker().deadLetters();
        pipeline.setStock(sku, stock);
    }

    /** Places an order that costs this much altogether, and returns its id. The service must accept it. */
    public String place(int quantity, String amount) {
        pipeline.setPrice(sku, new BigDecimal(amount).divide(BigDecimal.valueOf(quantity), 2, RoundingMode.UNNECESSARY));
        String key = UUID.randomUUID().toString();
        String id = pipeline.placeOrder(sku, quantity, amount, key).path("id").asText();
        placed.add(new Placed(id, key, quantity, amount));
        return id;
    }

    /** Places this many orders of different quantities and amounts, so that one cannot pass for another. */
    public List<String> placeMany(int count) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int number = placed.size() + 1;
            int quantity = 1 + number % 3;
            ids.add(place(quantity, new BigDecimal(10 + number + ".25").multiply(BigDecimal.valueOf(quantity)).toPlainString()));
        }
        return ids;
    }

    /** Sends every request again, as a client does that did not get the answer. */
    public void placeAgain() {
        for (Placed order : placed) {
            assertThat(pipeline.placeOrder(sku, order.quantity(), order.amount(), order.key()).path("id").asText()).isEqualTo(order.id());
        }
    }

    public String status(String id) {
        return pipeline.order(id).path("status").asText();
    }

    /** Refunds the order as an operator. From then on its money must have been taken once and given back once. */
    public void refund(String id) {
        pipeline.refundOrder(id, "Asked for by a system test");
        refunded.add(id);
    }

    /** The payment the order was authorized with. */
    public String paymentId(String id) {
        return pipeline.order(id).path("paymentId").asText();
    }

    public void awaitFinal() {
        // The slowest way to finish: a step times out (30 s), and so does the first try to undo it (30 s).
        await("every order to be in a final state").atMost(Duration.ofSeconds(120)).pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> assertThat(statuses().keySet()).isSubsetOf(FINAL));
        log.info("The orders ended as {}", statuses());
    }

    /** How many orders are in each status. */
    public Map<String, Long> statuses() {
        return placed.stream().collect(Collectors.groupingBy(order -> status(order.id()), TreeMap::new, Collectors.counting()));
    }

    /** Everything the services know about these orders, to compare before and after something that must change nothing. */
    public List<String> snapshot() {
        List<String> snapshot = new ArrayList<>();
        for (Placed order : placed) {
            JsonNode known = pipeline.order(order.id());
            snapshot.add(known.toString());
            snapshot.add(pipeline.atProvider(known.path("paymentId").asText()).toString());
            snapshot.add(payments(order).toString());
            snapshot.add(ledgerEntries(order).toString());
        }
        snapshot.add(pipeline.stock(sku).toString());
        snapshot.add(pipeline.balances().toString());
        return snapshot;
    }

    public void assertConsistent() {
        assertConsistent(0);
    }

    /**
     * Waits until nothing is on its way, then checks that every order is finished and that the provider, the payment
     * service, the inventory and the ledger all tell the same story about it.
     *
     * @param deadLetters how many messages the test meant to be dead-lettered
     */
    public void assertConsistent(int deadLetters) {
        awaitFinal();
        pipeline.awaitQuiet();

        SoftAssertions softly = new SoftAssertions();
        int confirmedQuantity = 0;
        for (Placed order : placed) {
            JsonNode known = pipeline.order(order.id());
            String status = known.path("status").asText();
            softly.assertThat(status).as("status of order %s", order.id()).isIn(FINAL);
            if (refunded.contains(order.id())) {
                softly.assertThat(status).as("status of refunded order %s", order.id()).isEqualTo("CANCELLED");
                checkRefunded(softly, order, known.path("paymentId").asText());
            } else if (status.equals("CONFIRMED")) {
                confirmedQuantity += order.quantity();
                checkConfirmed(softly, order, known.path("paymentId").asText());
            } else {
                checkNotCharged(softly, order, status);
            }
        }

        JsonNode level = pipeline.stock(sku);
        softly.assertThat(level.path("reserved").asInt()).as("reserved stock").isEqualTo(confirmedQuantity);
        softly.assertThat(level.path("available").asInt()).as("available stock").isEqualTo(stock - confirmedQuantity);
        checkLedgerTotals(softly);
        softly.assertThat(pipeline.broker().deadLetters() - deadLettersBefore).as("dead letters").isEqualTo(deadLetters);
        Pipeline.Reconciled reconciled = pipeline.reconcile();
        softly.assertThat(reconciled.exitCode()).as("reconciliation: %s", reconciled.report()).isZero();
        softly.assertAll();
    }

    private void checkConfirmed(SoftAssertions softly, Placed order, String paymentId) {
        String name = "CONFIRMED order " + order.id();
        BigDecimal amount = new BigDecimal(order.amount()).setScale(4);
        JsonNode held = pipeline.atProvider(paymentId);
        softly.assertThat(held.path("captures").asInt()).as("captures of %s", name).isEqualTo(1);
        softly.assertThat(held.path("authorizations").asInt()).as("authorizations of %s", name).isEqualTo(1);
        softly.assertThat(held.path("voids").asInt()).as("voids of %s", name).isZero();
        softly.assertThat(held.path("refunds").asInt()).as("refunds of %s", name).isZero();
        softly.assertThat(payments(order)).as("payments of %s", name)
                .containsExactly(Map.of("id", paymentId, "status", "SETTLED", "amount", amount));
        softly.assertThat(ledgerEntries(order)).as("ledger entries of %s", name)
                .containsExactly(Map.of("payment_id", paymentId, "amount", amount));
    }

    private void checkRefunded(SoftAssertions softly, Placed order, String paymentId) {
        String name = "refunded order " + order.id();
        BigDecimal amount = new BigDecimal(order.amount()).setScale(4);
        JsonNode held = pipeline.atProvider(paymentId);
        softly.assertThat(held.path("captures").asInt()).as("captures of %s", name).isEqualTo(1);
        softly.assertThat(held.path("refunds").asInt()).as("refunds of %s", name).isEqualTo(1);
        softly.assertThat(payments(order)).as("payments of %s", name)
                .containsExactly(Map.of("id", paymentId, "status", "REFUNDED", "amount", amount));
        softly.assertThat(ledgerEntries(order)).as("ledger entries of %s", name).containsExactlyInAnyOrder(
                Map.of("payment_id", paymentId, "amount", amount), Map.of("payment_id", paymentId, "amount", amount.negate()));
    }

    private void checkNotCharged(SoftAssertions softly, Placed order, String status) {
        String name = status + " order " + order.id();
        List<Map<String, Object>> payments = payments(order);
        softly.assertThat(payments).as("payments of %s", name).hasSizeLessThanOrEqualTo(1);
        for (Map<String, Object> payment : payments) {
            // Asked with the payment service's id: the order may have been given up before it heard of its payment.
            JsonNode held = pipeline.atProvider(payment.get("id").toString());
            softly.assertThat(held.path("captures").asInt()).as("captures of %s", name).isZero();
            softly.assertThat(held.path("status").asText()).as("what the provider holds for %s", name).isNotEqualTo("AUTHORIZED");
            softly.assertThat(payment.get("status")).as("payment of %s", name).isIn("VOIDED", "DECLINED");
        }
        softly.assertThat(ledgerEntries(order)).as("ledger entries of %s", name).isEmpty();
    }

    private void checkLedgerTotals(SoftAssertions softly) {
        Map<String, List<BigDecimal>> entries = new TreeMap<>();
        pipeline.ledgerDatabase().sql().sql("""
                        SELECT e.currency, sum(amount) AS total, count(*) AS entries
                        FROM journal_entries e JOIN journal_postings p ON p.entry_id = e.id AND account = 'PROVIDER_RECEIVABLE'
                        GROUP BY e.currency""")
                .query((rs, row) -> entries.put(rs.getString("currency"), List.of(rs.getBigDecimal("total"), rs.getBigDecimal("entries"))))
                .list();
        Map<String, List<BigDecimal>> balances = new TreeMap<>();
        pipeline.balances().forEach(balance -> balances.put(balance.path("currency").asText(),
                List.of(balance.path("total").decimalValue().setScale(4), balance.path("entries").decimalValue())));
        softly.assertThat(balances).as("ledger balances against the sum of the entries").isEqualTo(entries);
    }

    // There is no API that shows an order's payment or its ledger entry.

    private List<Map<String, Object>> payments(Placed order) {
        return pipeline.paymentDatabase().sql().sql("SELECT id::text AS id, status, amount FROM payments WHERE order_id = :id::uuid")
                .param("id", order.id()).query().listOfRows().stream().map(Orders::plain).toList();
    }

    public long ledgerEntryCount(String id) {
        return pipeline.ledgerDatabase().sql().sql("SELECT count(*) FROM journal_entries WHERE merchant_reference = :id")
                .param("id", id).query(Long.class).single();
    }

    /** Looked up by the order, not by its payment, so that a second payment for it would show. */
    private List<Map<String, Object>> ledgerEntries(Placed order) {
        return pipeline.ledgerDatabase().sql().sql("""
                        SELECT payment_id::text AS payment_id, amount
                        FROM journal_entries e JOIN journal_postings p ON p.entry_id = e.id AND account = 'PROVIDER_RECEIVABLE'
                        WHERE merchant_reference = :id""")
                .param("id", order.id()).query().listOfRows().stream().map(Orders::plain).toList();
    }

    /** The rows come in a map that ignores case, which is not equal to an ordinary one. */
    private static Map<String, Object> plain(Map<String, Object> row) {
        return new TreeMap<>(row);
    }
}
