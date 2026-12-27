package com.example.orders.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Stands in for the payment and inventory services over a real broker: it consumes their command topics and
 * publishes the events they would. By default it agrees to everything. A test scripts what it wants: decline,
 * fail, stay silent, answer only the second time, answer every event twice.
 *
 * It only sees commands sent after it is ready, so a test is never answered with an earlier test's commands.
 */
public class ParticipantSimulator implements AutoCloseable {

    public record Command(String type, UUID commandId, UUID orderId) {
    }

    /** An event to publish. A fresh event id each time, like a real participant, so a retried command gets a new answer. */
    public record Reply(String topic, String key, String json) {
    }

    @FunctionalInterface
    public interface Behaviour {
        List<Reply> respond(Command command);
    }

    public static final String PAYMENT_COMMANDS = "payment.commands";
    public static final String INVENTORY_COMMANDS = "inventory.commands";

    private final String bootstrapServers;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Behaviour> behaviours = new ConcurrentHashMap<>();
    private final List<Command> received = new CopyOnWriteArrayList<>();
    private final Map<UUID, UUID> paymentIds = new ConcurrentHashMap<>();
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile boolean running;
    private volatile boolean duplicateReplies;
    private Thread thread;

    public ParticipantSimulator(String bootstrapServers, KafkaTemplate<String, String> kafka) {
        this.bootstrapServers = bootstrapServers;
        this.kafka = kafka;
        agreeToEverything();
    }

    public ParticipantSimulator start() throws Exception {
        createTopics();
        running = true;
        thread = new Thread(this::loop, "participant-simulator");
        thread.setDaemon(true);
        thread.start();
        if (!ready.await(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("The simulator did not get its partitions in time");
        }
        return this;
    }

    // ---- scripting -----------------------------------------------------------------------------------------------

    /** The default: every command gets the answer a healthy participant gives. */
    public ParticipantSimulator agreeToEverything() {
        behaviours.clear();
        on("AuthorizePayment", command -> List.of(payment(command, "PaymentAuthorized", null)));
        on("ReserveStock", command -> List.of(inventory(command, "StockReserved", null)));
        on("SettlePayment", command -> List.of(payment(command, "PaymentSettled", null)));
        on("VoidPayment", command -> List.of(payment(command, "PaymentVoided", null)));
        on("RefundPayment", command -> List.of(payment(command, "PaymentRefunded", null)));
        on("ReleaseStock", command -> List.of(inventory(command, "StockReleased", null)));
        duplicateReplies = false;
        return this;
    }

    public ParticipantSimulator on(String commandType, Behaviour behaviour) {
        behaviours.put(commandType, behaviour);
        return this;
    }

    public ParticipantSimulator silentFor(String commandType) {
        return on(commandType, command -> List.of());
    }

    /** Answers a command only from its n-th appearance for an order: the earlier ones are lost. */
    public ParticipantSimulator answerFromAttempt(String commandType, int attempt, Behaviour behaviour) {
        Map<UUID, Integer> seen = new ConcurrentHashMap<>();
        return on(commandType, command ->
                seen.merge(command.orderId(), 1, Integer::sum) >= attempt ? behaviour.respond(command) : List.of());
    }

    public ParticipantSimulator publishEveryEventTwice(boolean twice) {
        this.duplicateReplies = twice;
        return this;
    }

    public Reply payment(Command command, String eventType, String reason) {
        UUID paymentId = paymentIds.computeIfAbsent(command.orderId(), id -> UUID.randomUUID());
        return new Reply("payment.events", paymentId.toString(),
                Events.paymentEventJson(UUID.randomUUID(), eventType, command.orderId(), paymentId, reason));
    }

    public Reply inventory(Command command, String eventType, String reason) {
        return new Reply("inventory.events", command.orderId().toString(),
                Events.inventoryEventJson(UUID.randomUUID(), eventType, command.orderId(), reason));
    }

    // ---- observing -----------------------------------------------------------------------------------------------

    /** The types of the commands the participants received for one order, in the order they arrived. */
    public List<String> commandsFor(UUID orderId) {
        return received.stream().filter(command -> command.orderId().equals(orderId)).map(Command::type).toList();
    }

    // ---- the loop ------------------------------------------------------------------------------------------------

    private void createTopics() throws Exception {
        try (Admin admin = Admin.create(Map.<String, Object>of("bootstrap.servers", bootstrapServers))) {
            for (String topic : List.of(PAYMENT_COMMANDS, INVENTORY_COMMANDS, "payment.events", "inventory.events")) {
                try {
                    admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException ex) {
                    if (!(ex.getCause() instanceof org.apache.kafka.common.errors.TopicExistsException)) {
                        throw ex;
                    }
                }
            }
        }
    }

    private void loop() {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ConsumerConfig.GROUP_ID_CONFIG, "participant-simulator-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config)) {
            consumer.subscribe(List.of(PAYMENT_COMMANDS, INVENTORY_COMMANDS));
            // Poll until the partitions are assigned, then fix the starting position at "now".
            while (running && consumer.assignment().isEmpty()) {
                consumer.poll(Duration.ofMillis(100));
            }
            for (TopicPartition partition : consumer.assignment()) {
                consumer.position(partition);
            }
            ready.countDown();
            while (running) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(100))) {
                    handle(record.value());
                }
            }
        }
    }

    private void handle(String body) {
        Command command;
        try {
            JsonNode json = mapper.readTree(body);
            command = new Command(json.get("commandType").asText(), UUID.fromString(json.get("commandId").asText()),
                    UUID.fromString(json.get("orderId").asText()));
        } catch (Exception ex) {
            return;
        }
        received.add(command);
        for (Reply reply : behaviours.getOrDefault(command.type(), c -> List.of()).respond(command)) {
            send(reply);
            if (duplicateReplies) {
                send(reply);
            }
        }
    }

    private void send(Reply reply) {
        try {
            kafka.send(reply.topic(), reply.key(), reply.json()).get(10, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new IllegalStateException("The simulator could not publish an event", ex);
        }
    }

    @Override
    public void close() throws Exception {
        running = false;
        if (thread != null) {
            thread.join(10_000);
        }
    }
}
