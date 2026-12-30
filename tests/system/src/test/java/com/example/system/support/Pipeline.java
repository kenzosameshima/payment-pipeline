package com.example.system.support;

import com.example.httpsecurity.test.TestTokens;
import com.example.reconciliation.Reconciliation;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.lifecycle.Startables;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;

/**
 * The whole system as docker-compose.yml runs it: every service from its own jar with its own database, one broker and the
 * provider simulator. A test may break any part of it; {@link #restore} puts it back.
 */
public final class Pipeline implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Pipeline.class);
    private static final String READINESS = "/actuator/health/readiness";

    private final Database orderDatabase = new Database("orders", "order-service");
    private final Database paymentDatabase = new Database("payments", "payment-service");
    private final Database inventoryDatabase = new Database("inventory", "inventory-service");
    private final Database ledgerDatabase = new Database("ledger", "ledger-service");
    private final Broker broker = new Broker();

    private final KeyPair keys = TestTokens.newKeyPair();
    /** What the provider wants to see before it answers. Every run has its own. */
    private final String providerKey = UUID.randomUUID().toString();
    private final Path logs = Path.of("target", "service-logs");
    private final Path publicKey = Path.of("target", "public.pem");
    private Reaper reaper;

    private ServiceProcess provider;
    private ServiceProcess payments;
    private ServiceProcess orders;
    private ServiceProcess inventory;
    private ServiceProcess ledger;

    private Pipeline() {
    }

    static Pipeline launch() {
        Pipeline pipeline = new Pipeline();
        try {
            pipeline.startAll();
            return pipeline;
        } catch (RuntimeException | Error ex) {
            pipeline.close();
            throw ex;
        }
    }

    private void startAll() {
        long began = System.nanoTime();
        prepareFiles();
        reaper = new Reaper(logs.resolve("reaper.log").toFile());
        Startables.deepStart(Stream.concat(databases().stream().map(Database::container), Stream.of(broker.container()))).join();
        databases().forEach(Database::migrate);
        broker.configure();

        int providerPort = Ports.free();
        provider = new ServiceProcess("provider-simulator", jar("provider-simulator", "-exec"), "/health", providerPort,
                Map.of("PORT", String.valueOf(providerPort), "PROVIDER_API_KEY", providerKey, "SIMULATOR_FAULTS_ENABLED", "true"), logs, reaper);
        ledger = service("ledger-service", ledgerDatabase, Map.of());
        inventory = service("inventory-service", inventoryDatabase, Map.of());
        // Nothing about the saga is set: the tests prove that its default timeouts are enough.
        orders = service("order-service", orderDatabase, Map.of());
        payments = service("payment-service", paymentDatabase, Map.of(
                "PAYMENTS_PROVIDER_BASE_URL", provider.url(),
                "PAYMENTS_PROVIDER_API_KEY", providerKey,
                // By default an attempt waits 30 s for a connection before it fails. Failing sooner makes a short outage
                // use up more attempts than a message is allowed for other failures, which is what must not matter.
                "SPRING_DATASOURCE_HIKARI_CONNECTIONTIMEOUT", "1000"));

        services().forEach(ServiceProcess::start);
        services().forEach(ServiceProcess::awaitReady);
        broker.awaitConsumers();
        log.info("The pipeline is up after {} s; its logs are in {}", Duration.ofNanos(System.nanoTime() - began).toSeconds(),
                logs.toAbsolutePath());
    }

    private void prepareFiles() {
        try {
            Files.createDirectories(logs);
            try (Stream<Path> old = Files.list(logs)) {
                for (Path file : old.toList()) {
                    Files.delete(file);
                }
            }
            Files.writeString(publicKey, "-----BEGIN PUBLIC KEY-----\n"
                    + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(keys.getPublic().getEncoded())
                    + "\n-----END PUBLIC KEY-----\n");
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private ServiceProcess service(String name, Database database, Map<String, String> more) {
        int port = Ports.free();
        Map<String, String> settings = new HashMap<>(database.settings());
        settings.put("SERVER_PORT", String.valueOf(port));
        settings.putAll(broker.settingsOf(name));
        settings.put("SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_PUBLICKEYLOCATION", publicKey.toUri().toString());
        settings.put("HTTPSECURITY_ISSUER", TestTokens.ISSUER);
        settings.putAll(more);
        return new ServiceProcess(name, jar(name, ""), READINESS, port, settings, logs, reaper);
    }

    private static Path jar(String service, String classifier) {
        String version = System.getProperty("pipeline.version", "0.1.0-SNAPSHOT");
        return Path.of("..", "..", "services", service, "target", service + "-" + version + classifier + ".jar");
    }

    // ---- the parts -------------------------------------------------------------------------------------------

    public ServiceProcess orderService() {
        return orders;
    }

    public ServiceProcess paymentService() {
        return payments;
    }

    public Database orderDatabase() {
        return orderDatabase;
    }

    public Database paymentDatabase() {
        return paymentDatabase;
    }

    public Database inventoryDatabase() {
        return inventoryDatabase;
    }

    public Database ledgerDatabase() {
        return ledgerDatabase;
    }

    public Broker broker() {
        return broker;
    }

    private List<Database> databases() {
        return List.of(orderDatabase, paymentDatabase, inventoryDatabase, ledgerDatabase);
    }

    private List<ServiceProcess> services() {
        return Stream.of(provider, payments, orders, inventory, ledger).filter(service -> service != null).toList();
    }

    // ---- the APIs --------------------------------------------------------------------------------------------

    /** What a unit costs from now on, in USD. */
    void setPrice(String sku, BigDecimal unitPrice) {
        Http.send("PUT", orders.url() + "/api/v1/prices/" + sku + "/USD", token("prices:operate"),
                Map.of("unitPrice", unitPrice.toPlainString()), Map.of()).expect(200);
    }

    /** Places an order and returns it as the service accepted it. */
    JsonNode placeOrder(String sku, int quantity, String amount, String idempotencyKey) {
        return Http.send("POST", orders.url() + "/api/v1/orders", token("orders:write"),
                Map.of("items", List.of(Map.of("sku", sku, "quantity", quantity)), "amount", amount, "currency", "USD"),
                Map.of("Idempotency-Key", idempotencyKey)).expect(202).json();
    }

    JsonNode order(String id) {
        return Http.get(orders.url() + "/api/v1/orders/" + id, token("orders:read")).expect(200).json();
    }

    void refundOrder(String id, String note) {
        operate(id, "refund", Map.of("note", note));
    }

    /** Resolves an order that needs attention as CANCELLED, as an operator. */
    public void cancelOrder(String id, String note) {
        operate(id, "resolve", Map.of("status", "CANCELLED", "note", note));
    }

    private void operate(String id, String action, Map<String, String> body) {
        Http.send("POST", orders.url() + "/api/v1/orders/" + id + "/" + action, token("orders:operate"), body, Map.of()).expect(200);
    }

    void setStock(String sku, int available) {
        Http.send("PUT", inventory.url() + "/api/v1/stock/" + sku, token("stock:operate"), Map.of("available", available), Map.of()).expect(200);
    }

    JsonNode stock(String sku) {
        return Http.get(inventory.url() + "/api/v1/stock/" + sku, token("stock:read")).expect(200).json();
    }

    JsonNode balances() {
        return Http.get(ledger.url() + "/api/v1/ledger/balances", token("ledger:read")).expect(200).json();
    }

    /** What the provider holds for a payment. It answers with zeros for one it has never heard of. */
    public JsonNode atProvider(String paymentId) {
        Http.Response response = Http.get(provider.url() + "/v1/payments/" + paymentId, providerKey);
        return response.status() == 404
                ? Http.JSON.valueToTree(Map.of("status", "NONE", "authorizations", 0, "captures", 0, "refunds", 0, "voids", 0))
                : response.expect(200).json();
    }

    /** The provider does what the next requests ask, but its answers never arrive. */
    public void loseProviderAnswers(int count) {
        Http.send("POST", provider.url() + "/simulator/faults", providerKey, Map.of("fault", "LOSE_RESPONSE", "count", count), Map.of()).expect(200);
    }

    /** A counter of a service, summed over the series whose labels contain this text; 0 if it has not counted yet. */
    public double metric(ServiceProcess service, String name, String labels) {
        return Http.get(service.url() + "/actuator/prometheus", token("metrics:read")).expect(200).body().lines()
                .filter(line -> line.startsWith(name + "{") && line.contains(labels))
                .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                .sum();
    }

    /** @param exitCode one of the constants of {@link Reconciliation} */
    public record Reconciled(int exitCode, String report) {
    }

    /**
     * Compares everything all tests have done so far. There is no grace period, so call it when the pipeline is quiet: then
     * any contradiction is a real one.
     */
    public Reconciled reconcile() {
        ByteArrayOutputStream report = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(report, true, StandardCharsets.UTF_8)) {
            int exitCode = Reconciliation.run(Map.of(
                    "RECONCILIATION_ORDERS_URL", orders.url(),
                    "RECONCILIATION_PAYMENTS_URL", payments.url(),
                    "RECONCILIATION_LEDGER_URL", ledger.url(),
                    "RECONCILIATION_PROVIDER_URL", provider.url(),
                    "RECONCILIATION_PROVIDER_API_KEY", providerKey,
                    "RECONCILIATION_TOKEN", token("reconciliation:read ledger:read"),
                    "RECONCILIATION_GRACE_PERIOD", "PT0S"), out, out);
            return new Reconciled(exitCode, report.toString(StandardCharsets.UTF_8));
        }
    }

    private String token(String scope) {
        return TestTokens.sign(TestTokens.claims("system-tests", scope).build(), keys);
    }

    // ---- being done ------------------------------------------------------------------------------------------

    /**
     * Returns when nothing is on its way any more: every message was handled, every outbox is empty and the provider owes
     * no answer. Only then does "there is no ledger entry" mean that there will be none. Returns how many messages each
     * partition has had.
     */
    public Map<TopicPartition, Long> awaitQuiet() {
        List<Map<TopicPartition, Long>> seen = new ArrayList<>();
        await("the pipeline to have nothing left to do").atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> {
                    // Work moves from a message to the provider or an outbox, and from there to a message. Looking at the
                    // messages before and after the rest means that none can have moved past unseen.
                    Map<TopicPartition, Long> before = broker.endOffsets();
                    assertNothing("unhandled messages", broker.backlog(before));
                    assertNothing("unanswered provider operations", pending(paymentDatabase,
                            "SELECT count(*) FROM provider_operations WHERE status = 'PENDING'"));
                    for (Database database : List.of(orderDatabase, paymentDatabase, inventoryDatabase)) {
                        assertNothing("unpublished messages", pending(database, "SELECT count(*) FROM outbox_events WHERE published_at IS NULL"));
                    }
                    Map<TopicPartition, Long> after = broker.endOffsets();
                    if (!after.equals(before)) {
                        throw new AssertionError("Messages are still being published");
                    }
                    seen.add(after);
                });
        return seen.getLast();
    }

    private static Collection<String> pending(Database database, String query) {
        long count = database.count(query);
        return count == 0 ? List.of() : List.of(count + " in " + database.settings().get("SPRING_DATASOURCE_URL"));
    }

    private static void assertNothing(String what, Collection<String> found) {
        if (!found.isEmpty()) {
            throw new AssertionError("There are " + what + ": " + found);
        }
    }

    // ---- between tests ---------------------------------------------------------------------------------------

    /** Starts whatever a test left down, so that the next one finds everything running. */
    void restore() {
        databases().forEach(Database::start);
        broker.start();
        services().forEach(ServiceProcess::start);
        services().forEach(ServiceProcess::awaitReady);
        broker.awaitConsumers();
    }

    void noteInLogs(String what) {
        services().forEach(service -> service.note(what));
    }

    /** The end of every service's log, for a failed test. */
    String logTails() {
        StringBuilder tails = new StringBuilder();
        for (ServiceProcess service : services()) {
            tails.append("\n---- ").append(service.name()).append(" (").append(service.logFile().toAbsolutePath()).append(")\n")
                    .append(service.logTail(40)).append('\n');
        }
        return tails.toString();
    }

    @Override
    public void close() {
        services().forEach(ServiceProcess::kill);
        if (reaper != null) {
            reaper.close();
        }
        broker.close();
        databases().forEach(database -> database.container().stop());
    }
}
