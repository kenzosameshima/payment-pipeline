package com.example.messaging.outbox;

/** Delivers one outbox message to the message broker. */
public interface OutboxPublisher {

    /**
     * Blocks until the broker has acknowledged the message.
     *
     * @throws OutboxPublishException if it was not acknowledged; it stays in the outbox and is retried
     */
    void publish(OutboxRecord record);
}
