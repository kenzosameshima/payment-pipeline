package com.example.messaging;

import com.example.messaging.consumer.ConsumerMetrics;
import com.example.messaging.consumer.ProcessedMessages;
import com.example.messaging.consumer.ProcessedMessagesPurger;
import com.example.messaging.outbox.OutboxPurger;
import com.example.messaging.outbox.OutboxRelay;
import com.example.messaging.outbox.OutboxWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * What a service gets from the library depends on what it switches on. A service that does not opt in must
 * get no polling and no table access: a relay that reads a table the service does not have would log an
 * error every poll for ever.
 */
class MessagingAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MessagingAutoConfiguration.class))
            .withBean(JdbcClient.class, () -> mock(JdbcClient.class))
            .withBean(KafkaTemplate.class, () -> mock(KafkaTemplate.class))
            .withBean(TransactionTemplate.class, () -> mock(TransactionTemplate.class))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

    @Test
    void aServiceThatOptsInToNothingGetsNoTableAccessAtAll() {
        runner.run(context -> {
            assertThat(context).doesNotHaveBean(OutboxWriter.class);
            assertThat(context).doesNotHaveBean(OutboxRelay.class);
            assertThat(context).doesNotHaveBean(OutboxPurger.class);
            assertThat(context).doesNotHaveBean(ProcessedMessages.class);
            assertThat(context).doesNotHaveBean(ProcessedMessagesPurger.class);
        });
    }

    @Test
    void theErrorHandlingNeedsNoTablesSoItIsAlwaysOn() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(ConsumerMetrics.class);
            assertThat(context).hasSingleBean(CommonErrorHandler.class);
        });
    }

    @Test
    void enablingTheOutboxAddsTheWriterTheRelayAndThePurge() {
        runner.withPropertyValues("outbox.enabled=true").run(context -> {
            assertThat(context).hasSingleBean(OutboxWriter.class);
            assertThat(context).hasSingleBean(OutboxRelay.class);
            assertThat(context).hasSingleBean(OutboxPurger.class);
            assertThat(context).doesNotHaveBean(ProcessedMessages.class);
        });
    }

    @Test
    void theRelayCanBeSwitchedOffWhileKeepingTheWriter() {
        runner.withPropertyValues("outbox.enabled=true", "outbox.relay.enabled=false").run(context -> {
            assertThat(context).hasSingleBean(OutboxWriter.class);
            assertThat(context).doesNotHaveBean(OutboxRelay.class);
            assertThat(context).doesNotHaveBean(OutboxPurger.class);
        });
    }

    @Test
    void enablingDedupAddsTheClaimAndItsPurgeButNoOutbox() {
        runner.withPropertyValues("messaging.dedup.enabled=true").run(context -> {
            assertThat(context).hasSingleBean(ProcessedMessages.class);
            assertThat(context).hasSingleBean(ProcessedMessagesPurger.class);
            assertThat(context).doesNotHaveBean(OutboxWriter.class);
            assertThat(context).doesNotHaveBean(OutboxRelay.class);
        });
    }
}
