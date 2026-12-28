package com.example.messaging.outbox;

import java.util.concurrent.CompletableFuture;

/** Delivers one outbox message to the message broker. */
public interface OutboxPublisher {

    /**
     * Sends the message without waiting for the broker. Never throws: every failure is in the future.
     *
     * @return completes when the broker has acknowledged the message, or with an {@link OutboxPublishException} if it did not;
     *         the message then stays in the outbox and is retried
     */
    CompletableFuture<Void> publish(OutboxRecord record);
}
