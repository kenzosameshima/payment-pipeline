package com.example.ledger.consumer;

import com.example.ledger.event.PaymentEvent;
import com.example.ledger.event.PaymentEventParser;
import com.example.ledger.ledger.LedgerService;
import com.example.ledger.ledger.LedgerService.Outcome;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumes payment events one at a time. The offset is committed only after the ledger transaction
 * commits (ack mode RECORD), so a crash re-delivers the event and the ledger absorbs the duplicate.
 *
 * Failures are handled by the container's error handler, not here: transient ones are retried with
 * backoff, malformed messages go straight to the dead-letter topic (see {@link KafkaErrorHandling}).
 */
@Component
public class PaymentEventListener {

    static final String LISTENER_ID = "ledger-consumer";

    private static final Logger log = LoggerFactory.getLogger(PaymentEventListener.class);

    private final PaymentEventParser parser;
    private final LedgerService ledger;
    private final LedgerMetrics metrics;

    public PaymentEventListener(PaymentEventParser parser, LedgerService ledger, LedgerMetrics metrics) {
        this.parser = parser;
        this.ledger = ledger;
        this.metrics = metrics;
    }

    // groupId is explicit: by default the listener id doubles as the consumer group, which would silently
    // ignore spring.kafka.consumer.group-id and store offsets under the id instead.
    @KafkaListener(id = LISTENER_ID, groupId = "${spring.kafka.consumer.group-id}", topics = "${ledger.topic:payment.events}")
    public void onMessage(ConsumerRecord<String, String> record) {
        PaymentEvent event = parser.parse(record.value());
        Outcome outcome = ledger.handle(event);
        metrics.outcome(outcome);
        log.debug("{} {} for payment {} (partition {}, offset {})",
                outcome, event.eventType(), event.paymentId(), record.partition(), record.offset());
    }
}
