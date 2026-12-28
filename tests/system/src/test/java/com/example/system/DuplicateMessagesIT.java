package com.example.system;

import com.example.system.support.Orders;
import com.example.system.support.Pipeline;
import com.example.system.support.PipelineExtension;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Every message is delivered again after it was handled, as a crash or a rewound consumer group can cause. */
@ExtendWith(PipelineExtension.class)
class DuplicateMessagesIT {

    private static final List<String> TOPICS = List.of("payment.commands", "inventory.commands", "payment.events", "inventory.events");

    @Test
    void messagesDeliveredAgainChangeNothing(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 10);
        List<String> ids = List.of(orders.place(2, "125.50"), orders.place(1, "402"), orders.place(50, "80.50"));
        orders.assertConsistent();
        assertThat(ids).extracting(orders::status).containsExactly("CONFIRMED", "REJECTED", "CANCELLED");
        Map<TopicPartition, Long> messagesBefore = pipeline.awaitQuiet();
        List<String> before = orders.snapshot();

        Map<TopicPartition, Long> expected = new HashMap<>(messagesBefore);
        for (String topic : TOPICS) {
            // Every one of them carries its order's id in the body.
            List<ConsumerRecord<String, String>> delivered = pipeline.broker().read(topic).stream()
                    .filter(record -> ids.stream().anyMatch(record.value()::contains))
                    .toList();
            assertThat(delivered).as("messages of %s", topic).hasSizeGreaterThanOrEqualTo(ids.size() - 1);
            pipeline.broker().publish(topic, delivered);
            delivered.forEach(record -> expected.merge(new TopicPartition(topic, record.partition()), 1L, Long::sum));
        }
        orders.placeAgain();

        // The services handled the repeated messages and published nothing because of them.
        assertThat(pipeline.awaitQuiet()).isEqualTo(expected);
        assertThat(orders.snapshot()).isEqualTo(before);
        orders.assertConsistent();
    }
}
