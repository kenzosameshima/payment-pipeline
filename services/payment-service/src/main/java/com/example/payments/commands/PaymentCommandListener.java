package com.example.payments.commands;

import com.example.payments.commands.PaymentCommandHandler.Outcome;
import com.example.payments.service.PaymentMetrics;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumes commands one at a time. The offset is committed only after the handler's transaction commits (ack
 * mode RECORD), so a crash redelivers the command and the handler absorbs the duplicate.
 *
 * Failures are handled by the container's error handler from the messaging library, not here: transient ones
 * are retried with backoff, malformed commands go straight to {@code payment.commands.DLT}.
 */
@Component
public class PaymentCommandListener {

    static final String LISTENER_ID = "payment-command-consumer";

    private static final Logger log = LoggerFactory.getLogger(PaymentCommandListener.class);

    private final PaymentCommandParser parser;
    private final PaymentCommandHandler handler;
    private final PaymentMetrics metrics;

    public PaymentCommandListener(PaymentCommandParser parser, PaymentCommandHandler handler, PaymentMetrics metrics) {
        this.parser = parser;
        this.handler = handler;
        this.metrics = metrics;
    }

    // groupId is explicit: by default the listener id doubles as the consumer group, which would silently
    // ignore spring.kafka.consumer.group-id and store offsets under the id instead.
    @KafkaListener(id = LISTENER_ID, groupId = "${spring.kafka.consumer.group-id}", topics = "${payments.commands.topic:payment.commands}")
    public void onMessage(ConsumerRecord<String, String> record) {
        PaymentCommand command = parser.parse(record.value());
        Outcome outcome = handler.handle(command);
        metrics.commandHandled(outcome.name());
        log.debug("{} {} for order {} (partition {}, offset {})",
                outcome, command.type(), command.orderId(), record.partition(), record.offset());
    }
}
