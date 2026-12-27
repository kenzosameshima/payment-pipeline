package com.example.messaging.outbox;

import com.example.messaging.support.KafkaTestSupport;
import com.example.messaging.support.PostgresTestConfig;
import com.example.messaging.support.RedpandaTestConfig;
import com.example.messaging.testapp.MessagingTestApplication;
import com.example.observability.Traces;
import io.micrometer.tracing.Span;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.redpanda.RedpandaContainer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** A message belongs to the trace that wrote it, although the relay sends it later from a thread that is in no trace. */
@SpringBootTest(classes = MessagingTestApplication.class, properties = {
        "spring.kafka.listener.auto-startup=false", "management.tracing.sampling.probability=1.0"})
@AutoConfigureObservability
@Import({PostgresTestConfig.class, RedpandaTestConfig.class})
class OutboxTracingTest {

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private Traces traces;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private RedpandaContainer redpanda;

    private final String topic = "tracing." + UUID.randomUUID();
    private final UUID key = UUID.randomUUID();

    @Test
    void aMessageIsPublishedAsAStepOfTheTraceThatWroteIt() {
        String trace = writeInANewTrace("OrderPlaced");

        ConsumerRecord<String, String> published = read(1).getFirst();

        String header = KafkaTestSupport.header(published, "traceparent");
        assertThat(traceOf(header)).isEqualTo(trace);
        assertThat(header).as("the step that published it, not the one that wrote it").isNotEqualTo(storedTraces().getFirst());
        assertThat(published.headers().headers("traceparent")).hasSize(1);
    }

    @Test
    void aMessageWrittenInNoTraceContinuesThePreviousOneOfItsKey() {
        // What a timeout does: a scheduled job decides something about an order whose request is long over.
        String trace = writeInANewTrace("AuthorizePayment");
        write("VoidPayment");

        assertThat(storedTraces()).hasSize(2).allSatisfy(stored -> assertThat(traceOf(stored)).isEqualTo(trace));
    }

    @Test
    void aMessageWithoutAnyTraceIsPublishedWithoutTheHeader() {
        write("OrderPlaced");

        ConsumerRecord<String, String> published = read(1).getFirst();

        assertThat(storedTraces()).containsExactly((String) null);
        assertThat(published.headers().lastHeader("traceparent")).isNull();
    }

    private String writeInANewTrace(String type) {
        String trace = UUID.randomUUID().toString().replace("-", "");
        traces.resume("00-" + trace + "-b7ad6b7169203331-01", "request", Span.Kind.SERVER, () -> write(type));
        return trace;
    }

    private void write(String type) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                writer.record(UUID.randomUUID(), topic, key, type, Map.of("type", type)));
    }

    private List<String> storedTraces() {
        return jdbc.queryForList("SELECT traceparent FROM outbox_events WHERE aggregate_id = ? ORDER BY id", String.class, key);
    }

    private static String traceOf(String traceparent) {
        return traceparent.split("-")[1];
    }

    private List<ConsumerRecord<String, String>> read(int expected) {
        return KafkaTestSupport.read(redpanda.getBootstrapServers(), topic,
                record -> key.toString().equals(record.key()), expected, Duration.ofSeconds(30), Duration.ZERO);
    }
}
