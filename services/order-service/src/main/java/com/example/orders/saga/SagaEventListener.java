package com.example.orders.saga;

import com.example.orders.saga.OrderSaga.Outcome;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Consumes the events of the payment and inventory services and hands the ones that concern an order to the saga.
 * The offset is committed only after the saga's transaction commits (ack mode RECORD), so a crash redelivers the
 * event and the saga absorbs the duplicate.
 *
 * Failures are handled by the container's error handler from the messaging library, not here: transient ones are
 * retried with backoff, malformed messages go straight to the dead-letter topic of the topic they came from.
 */
@Component
public class SagaEventListener {

    static final String LISTENER_ID = "order-saga-consumer";

    private static final Logger log = LoggerFactory.getLogger(SagaEventListener.class);

    private final SagaEventParser parser;
    private final OrderSaga saga;
    private final SagaMetrics metrics;

    public SagaEventListener(SagaEventParser parser, OrderSaga saga, SagaMetrics metrics) {
        this.parser = parser;
        this.saga = saga;
        this.metrics = metrics;
    }

    // groupId is explicit: by default the listener id doubles as the consumer group, which would silently
    // ignore spring.kafka.consumer.group-id and store offsets under the id instead.
    @KafkaListener(id = LISTENER_ID, groupId = "${spring.kafka.consumer.group-id}",
            topics = {"${saga.topics.payment-events:payment.events}", "${saga.topics.inventory-events:inventory.events}"})
    public void onMessage(ConsumerRecord<String, String> record) {
        Optional<SagaEvent> event = parser.parse(record.value());
        if (event.isEmpty()) {
            metrics.event("not_for_saga");
            return;
        }
        Outcome outcome = saga.on(event.get());
        metrics.event(outcome.name());
        log.debug("{} {} for order {} (topic {}, partition {}, offset {})",
                outcome, event.get().type(), event.get().orderId(), record.topic(), record.partition(), record.offset());
    }
}
