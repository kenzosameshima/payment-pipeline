package com.example.system.support;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.ListOffsetsResult.ListOffsetsResultInfo;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;

/**
 * The Redpanda broker, started as in docker-compose.yml, with a certificate of scripts/dev-certs.sh and the users and permissions
 * of kafka/setup.sh, and what can be seen and done on it as its superuser.
 */
public final class Broker {

    public static final String DEAD_LETTER_SUFFIX = ".DLT";

    /** Who reads what: the consumer groups in the services' application.yml. */
    private static final Map<String, List<String>> TOPICS_BY_GROUP = Map.of(
            "payment-service", List.of("payment.commands"),
            "inventory-service", List.of("inventory.commands"),
            "order-service", List.of("payment.events", "inventory.events"),
            "ledger-service", List.of("payment.events"));

    private static final String SUPERUSER = "admin";
    private static final List<String> USERS = List.of("order-service", "payment-service", "inventory-service", "ledger-service", "operator");

    /** The script runs in the container, which has what it needs. The broker's private key never leaves it. */
    private static final String CERTIFICATES = "/tmp/certs";
    private static final String AUTHORITY = CERTIFICATES + "/ca.pem";
    private static final String CERTIFICATE = "enabled: true, cert_file: " + CERTIFICATES + "/broker.pem, key_file: "
            + CERTIFICATES + "/broker-key.pem";

    private final int port = Ports.free();
    private final Path authority = Path.of("target", "broker-ca.pem");
    private final GenericContainer<?> container;
    private Admin admin;

    Broker() {
        container = new GenericContainer<>("docker.redpanda.com/redpandadata/redpanda:v24.2.7")
                // Making the certificates again does nothing, so the broker keeps its own when it comes back after a crash.
                .withCreateContainerCmdModifier(create -> create.withEntrypoint(
                        "bash", "-c", "bash /scripts/dev-certs.sh " + CERTIFICATES + " && exec rpk \"$@\"", "rpk"))
                .withCommand("redpanda", "start", "--smp=1", "--memory=512M", "--overprovisioned", "--node-id=0",
                        "--kafka-addr=internal://0.0.0.0:9092,external://0.0.0.0:19092",
                        "--advertise-kafka-addr=internal://localhost:9092,external://" + address(),
                        "--set", "redpanda.kafka_api_tls=[{name: internal, " + CERTIFICATE + "}, {name: external, " + CERTIFICATE + "}]",
                        "--set", "redpanda.admin_api_tls=[{" + CERTIFICATE + "}]")
                .withEnv("RP_BOOTSTRAP_USER", SUPERUSER + ":" + password(SUPERUSER) + ":SCRAM-SHA-256")
                .withEnv("RPK_USER", SUPERUSER)
                .withEnv("RPK_PASS", password(SUPERUSER))
                .withEnv("RPK_SASL_MECHANISM", "SCRAM-SHA-256")
                .withEnv("RPK_BROKERS", "localhost:9092")
                .withEnv("RPK_ADMIN_HOSTS", "localhost:9644")
                .withEnv("RPK_TLS_ENABLED", "true")
                .withEnv("RPK_TLS_CA", AUTHORITY)
                .withEnv("RPK_ADMIN_TLS_ENABLED", "true")
                .withEnv("RPK_ADMIN_TLS_CA", AUTHORITY)
                .withCopyFileToContainer(MountableFile.forHostPath("../../scripts/dev-certs.sh"), "/scripts/dev-certs.sh")
                .withCopyFileToContainer(MountableFile.forHostPath("../../kafka/bootstrap.yaml"), "/etc/redpanda/.bootstrap.yaml")
                .withCopyFileToContainer(MountableFile.forHostPath("../../kafka/setup.sh"), "/kafka/setup.sh")
                .withExposedPorts(19092)
                .waitingFor(Wait.forLogMessage(".*Successfully started Redpanda!.*", 1));
        container.setPortBindings(List.of(port + ":19092"));
    }

    GenericContainer<?> container() {
        return container;
    }

    String address() {
        return DockerClientFactory.instance().dockerHostIpAddress() + ":" + port;
    }

    void configure() {
        container.copyFileFromContainer(AUTHORITY, authority.toString());
        try {
            List<String> command = new ArrayList<>(List.of("env"));
            USERS.forEach(user -> command.add(user.toUpperCase(Locale.ROOT).replace('-', '_') + "_PASSWORD=" + password(user)));
            command.addAll(List.of("bash", "/kafka/setup.sh"));
            var result = container.execInContainer(command.toArray(String[]::new));
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("Cannot configure the broker: " + result);
            }
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
        admin = Admin.create(clientOf(SUPERUSER));
    }

    /** What a service needs to trust the broker and log in as itself, as in docker-compose.yml. */
    Map<String, String> settingsOf(String service) {
        return Map.of(
                "SPRING_KAFKA_BOOTSTRAP_SERVERS", address(),
                "SPRING_KAFKA_SECURITY_PROTOCOL", "SASL_SSL",
                "SPRING_KAFKA_SSL_TRUSTSTORETYPE", "PEM",
                "SPRING_KAFKA_SSL_TRUSTSTORELOCATION", authority.toUri().toString(),
                "SPRING_KAFKA_PROPERTIES_SASL_MECHANISM", "SCRAM-SHA-256",
                "SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG", login(service));
    }

    /** The settings of a Kafka client with the rights of this user, and nothing more. */
    public Map<String, Object> clientOf(String user) {
        return Map.of(
                "bootstrap.servers", address(),
                "security.protocol", "SASL_SSL",
                "ssl.truststore.type", "PEM",
                "ssl.truststore.location", authority.toAbsolutePath().toString(),
                "sasl.mechanism", "SCRAM-SHA-256",
                "sasl.jaas.config", login(user));
    }

    private static String login(String user) {
        return "org.apache.kafka.common.security.scram.ScramLoginModule required username=\"" + user
                + "\" password=\"" + password(user) + "\";";
    }

    private static String password(String user) {
        return user + "_pass";
    }

    public void kill() {
        Outage.begin(container, "broker");
    }

    /** Starts the broker again if it is down, and returns when it answers. */
    public void start() {
        Outage.end(container, "broker");
        await("the broker to answer").atMost(Duration.ofSeconds(60)).ignoreExceptions()
                .until(() -> !endOffsets().isEmpty());
    }

    /** Waits until every service is a member of its group and has its partitions, so a test does not pay for a rebalance. */
    void awaitConsumers() {
        await("every consumer to have its partitions").atMost(Duration.ofSeconds(60)).ignoreExceptions().until(() -> {
            var groups = get(admin.describeConsumerGroups(TOPICS_BY_GROUP.keySet()).all());
            return TOPICS_BY_GROUP.entrySet().stream().allMatch(entry -> groups.get(entry.getKey()).members().stream()
                    .flatMap(member -> member.assignment().topicPartitions().stream())
                    .map(TopicPartition::topic)
                    .collect(Collectors.toSet())
                    .containsAll(entry.getValue()));
        });
    }

    /** How many messages each partition of the pipeline's topics has had, dead letters included. */
    public Map<TopicPartition, Long> endOffsets() {
        Collection<String> topics = get(admin.listTopics().names()).stream().filter(topic -> !topic.startsWith("_")).toList();
        Map<TopicPartition, OffsetSpec> latest = get(admin.describeTopics(topics).allTopicNames()).values().stream()
                .flatMap(topic -> topic.partitions().stream().map(partition -> new TopicPartition(topic.name(), partition.partition())))
                .collect(Collectors.toMap(partition -> partition, partition -> OffsetSpec.latest()));
        Map<TopicPartition, Long> ends = new TreeMap<>(java.util.Comparator.comparing(TopicPartition::toString));
        for (Map.Entry<TopicPartition, ListOffsetsResultInfo> end : get(admin.listOffsets(latest).all()).entrySet()) {
            ends.put(end.getKey(), end.getValue().offset());
        }
        return ends;
    }

    public long deadLetters() {
        return endOffsets().entrySet().stream()
                .filter(end -> end.getKey().topic().endsWith(DEAD_LETTER_SUFFIX))
                .mapToLong(Map.Entry::getValue)
                .sum();
    }

    /** What is published but not yet handled, by group and partition; empty when every consumer has kept up. */
    Collection<String> backlog(Map<TopicPartition, Long> ends) {
        Collection<String> behind = new TreeSet<>();
        TOPICS_BY_GROUP.forEach((group, topics) -> {
            Map<TopicPartition, OffsetAndMetadata> committed = get(admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata());
            ends.forEach((partition, end) -> {
                OffsetAndMetadata position = committed.get(partition);
                long handled = position == null ? 0 : position.offset();
                if (topics.contains(partition.topic()) && handled < end) {
                    behind.add(group + " has handled " + handled + " of " + end + " messages of " + partition);
                }
            });
        });
        return behind;
    }

    /** Everything a topic holds, oldest first within a partition. */
    public List<ConsumerRecord<String, String>> read(String topic) {
        Map<String, Object> settings = new HashMap<>(clientOf(SUPERUSER));
        settings.put("enable.auto.commit", false);
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        // No group: reading must not disturb the services' offsets.
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(settings, new StringDeserializer(), new StringDeserializer())) {
            List<TopicPartition> partitions = consumer.partitionsFor(topic).stream()
                    .map(partition -> new TopicPartition(topic, partition.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> ends = consumer.endOffsets(partitions);
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (partitions.stream().anyMatch(partition -> consumer.position(partition) < ends.get(partition))) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("Could not read all of " + topic + " in time");
                }
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
        }
        return records;
    }

    /** Publishes these messages again to the topic, with the key, body and headers they have, in this order. */
    public void publish(String topic, List<ConsumerRecord<String, String>> records) {
        Map<String, Object> settings = new HashMap<>(clientOf(SUPERUSER));
        settings.put("acks", "all");
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(settings, new StringSerializer(), new StringSerializer())) {
            for (ConsumerRecord<String, String> record : records) {
                get(producer.send(new ProducerRecord<>(topic, null, record.key(), record.value(), record.headers())));
            }
        }
    }

    void close() {
        if (admin != null) {
            admin.close(Duration.ofSeconds(1));
        }
        container.stop();
    }

    private static <T> T get(java.util.concurrent.Future<T> future) {
        try {
            return future.get(20, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        } catch (ExecutionException | TimeoutException ex) {
            throw new IllegalStateException("The broker did not answer", ex);
        }
    }

    private static <T> T get(org.apache.kafka.common.KafkaFuture<T> future) {
        return get(future.toCompletionStage().toCompletableFuture());
    }
}
