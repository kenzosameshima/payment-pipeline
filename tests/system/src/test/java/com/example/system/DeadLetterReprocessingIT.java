package com.example.system;

import com.example.system.support.Broker;
import com.example.system.support.Orders;
import com.example.system.support.Pipeline;
import com.example.system.support.PipelineExtension;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The procedure of ADR 0002 for a dead letter: fix the cause, then publish the message to its topic again. */
@ExtendWith(PipelineExtension.class)
class DeadLetterReprocessingIT {

    private static final String TOPIC = "payment.events";
    private static final String DEAD_LETTERS = TOPIC + Broker.DEAD_LETTER_SUFFIX;

    /**
     * The cause is a column renamed under the running ledger, as by a migration deployed before the version that knows it.
     * The message is fine and so is the connection, so this is neither a malformed message nor an outage.
     */
    @Test
    void aReprocessedDeadLetterIsAppliedOnce(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 10);
        long deadLettersBefore = pipeline.broker().deadLetters();

        String order;
        rename(pipeline, "recorded_at", "booked_at");
        try {
            order = orders.place(2, "125.50");
            await("the settlement to be dead-lettered").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(200))
                    .until(() -> pipeline.broker().deadLetters() > deadLettersBefore);
        } finally {
            rename(pipeline, "booked_at", "recorded_at");
        }
        pipeline.awaitQuiet();
        assertThat(orders.status(order)).as("the order does not depend on the ledger").isEqualTo("CONFIRMED");
        assertThat(orders.ledgerEntryCount(order)).as("ledger entries before reprocessing").isZero();

        List<ConsumerRecord<String, String>> deadLetters = pipeline.broker().read(DEAD_LETTERS).stream()
                .filter(record -> record.value().contains(order))
                .toList();
        assertThat(deadLetters).singleElement().satisfies(record -> {
            assertThat(record.key()).isEqualTo(orders.paymentId(order));
            assertThat(record.value()).contains("PaymentSettled");
        });
        pipeline.broker().publish(TOPIC, deadLetters);
        orders.assertConsistent(1);

        // Whoever does this by hand may do it twice.
        pipeline.broker().publish(TOPIC, deadLetters);
        orders.assertConsistent(1);
    }

    private static void rename(Pipeline pipeline, String from, String to) {
        pipeline.ledgerDatabase().sql().sql("ALTER TABLE journal_entries RENAME COLUMN " + from + " TO " + to).update();
    }
}
