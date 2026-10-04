package com.example.payments.outbox;

/** Delivers one outbox event to the message broker. */
public interface OutboxPublisher {

    /**
     * Blocks until the broker has acknowledged the event.
     *
     * @throws OutboxPublishException if the event was not acknowledged; it stays in the outbox and is retried
     */
    void publish(OutboxEvent event);
}
