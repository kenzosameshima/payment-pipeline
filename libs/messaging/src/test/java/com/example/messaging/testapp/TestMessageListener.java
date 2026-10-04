package com.example.messaging.testapp;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * A listener whose behaviour each test sets: it can fail a set number of times, fail for ever, or succeed.
 * Messages it handled successfully are recorded in {@link #handled}.
 */
@Component
public class TestMessageListener {

    public static final String TOPIC = "test.messages";
    public static final String GROUP = "messaging-test";

    public final List<String> handled = new CopyOnWriteArrayList<>();
    public volatile Consumer<String> behaviour = value -> { };

    @KafkaListener(id = "test-listener", groupId = GROUP, topics = TOPIC)
    public void onMessage(ConsumerRecord<String, String> record) {
        behaviour.accept(record.value());
        handled.add(record.value());
    }
}
