package com.example.messaging;

import com.example.messaging.consumer.ConsumerMetrics;
import com.example.messaging.consumer.DeadLetterErrorHandling;
import com.example.messaging.consumer.MessagingProperties;
import com.example.messaging.consumer.ProcessedMessages;
import com.example.messaging.consumer.ProcessedMessagesPurger;
import com.example.messaging.outbox.KafkaOutboxPublisher;
import com.example.messaging.outbox.OutboxMetrics;
import com.example.messaging.outbox.OutboxProperties;
import com.example.messaging.outbox.OutboxPublisher;
import com.example.messaging.outbox.OutboxPurger;
import com.example.messaging.outbox.OutboxRelay;
import com.example.messaging.outbox.OutboxRepository;
import com.example.messaging.outbox.OutboxWriter;
import com.example.observability.ObservabilityAutoConfiguration;
import com.example.observability.Traces;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Wires the messaging building blocks into a service that has a DataSource and Kafka.
 *
 * Features that need tables are opt-in, so a service enables exactly what it uses and nothing polls a
 * table it does not have:
 * <ul>
 *   <li>{@code outbox.enabled=true}: the outbox writer, and the relay and purge that publish and trim it.
 *       Needs the {@code outbox_events} table.</li>
 *   <li>{@code messaging.dedup.enabled=true}: the processed-message claim and its purge. Needs the
 *       {@code processed_events} table.</li>
 * </ul>
 * The consumer error handling (retries with backoff, dead letters, metrics) needs no tables and is always
 * on when Kafka is present. The tables' DDL is in messaging/schema.sql.
 */
@AutoConfiguration(after = {
        JdbcClientAutoConfiguration.class,
        JacksonAutoConfiguration.class,
        KafkaAutoConfiguration.class,
        ObservabilityAutoConfiguration.class,
        TransactionAutoConfiguration.class},
        // By name: the actuator is optional here, but its MeterRegistry must exist before the metrics beans are considered.
        afterName = {
                "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
                "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration"})
@ConditionalOnClass({JdbcClient.class, KafkaTemplate.class})
@EnableScheduling
@EnableConfigurationProperties({OutboxProperties.class, MessagingProperties.class})
public class MessagingAutoConfiguration {

    // ---- producing: the transactional outbox ------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "outbox.enabled", havingValue = "true")
    static class OutboxConfiguration {

        @Bean
        @ConditionalOnBean(JdbcClient.class)
        @ConditionalOnMissingBean
        OutboxRepository outboxRepository(JdbcClient jdbc) {
            return new OutboxRepository(jdbc);
        }

        @Bean
        @ConditionalOnBean({OutboxRepository.class, ObjectMapper.class})
        @ConditionalOnMissingBean
        OutboxWriter outboxWriter(OutboxRepository repository, ObjectMapper objectMapper, ObjectProvider<Traces> traces) {
            return new OutboxWriter(repository, objectMapper, traces.getIfAvailable(() -> Traces.NONE));
        }

        @Bean
        @ConditionalOnBean({OutboxRepository.class, MeterRegistry.class})
        @ConditionalOnMissingBean
        OutboxMetrics outboxMetrics(MeterRegistry registry, OutboxRepository repository) {
            return new OutboxMetrics(registry, repository);
        }

        @Bean
        @ConditionalOnBean(KafkaTemplate.class)
        @ConditionalOnMissingBean
        OutboxPublisher outboxPublisher(KafkaTemplate<String, String> kafka, ObjectProvider<Traces> traces, OutboxProperties properties) {
            return new KafkaOutboxPublisher(kafka, traces.getIfAvailable(() -> Traces.NONE), properties);
        }

        @Bean
        @ConditionalOnBean({OutboxRepository.class, OutboxPublisher.class, OutboxMetrics.class, TransactionTemplate.class})
        @ConditionalOnProperty(name = "outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
        OutboxRelay outboxRelay(OutboxRepository repository, OutboxPublisher publisher, OutboxProperties properties,
                                OutboxMetrics metrics, TransactionTemplate transactions) {
            return new OutboxRelay(repository, publisher, properties, metrics, transactions);
        }

        @Bean
        @ConditionalOnBean(OutboxRepository.class)
        @ConditionalOnProperty(name = "outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
        OutboxPurger outboxPurger(OutboxRepository repository, OutboxProperties properties) {
            return new OutboxPurger(repository, properties);
        }
    }

    // ---- consuming: the processed-message record --------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "messaging.dedup.enabled", havingValue = "true")
    static class DedupConfiguration {

        @Bean
        @ConditionalOnBean(JdbcClient.class)
        @ConditionalOnMissingBean
        ProcessedMessages processedMessages(JdbcClient jdbc) {
            return new ProcessedMessages(jdbc);
        }

        @Bean
        @ConditionalOnBean(ProcessedMessages.class)
        @ConditionalOnProperty(name = "messaging.dedup.purge.enabled", havingValue = "true", matchIfMissing = true)
        ProcessedMessagesPurger processedMessagesPurger(ProcessedMessages processedMessages, MessagingProperties properties) {
            return new ProcessedMessagesPurger(processedMessages, properties);
        }
    }

    // ---- consuming: retries, dead letters and metrics (no tables needed) ---------------------------------

    @Configuration(proxyBeanMethods = false)
    static class ErrorHandlingConfiguration {

        @Bean
        @ConditionalOnBean(MeterRegistry.class)
        @ConditionalOnMissingBean
        ConsumerMetrics consumerMetrics(MeterRegistry registry) {
            return new ConsumerMetrics(registry);
        }

        @Bean
        @ConditionalOnBean({KafkaTemplate.class, ConsumerMetrics.class})
        @ConditionalOnMissingBean(CommonErrorHandler.class)
        CommonErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka, MessagingProperties properties, ConsumerMetrics metrics) {
            return DeadLetterErrorHandling.errorHandler(kafka, properties.consumer().retry(), metrics);
        }
    }
}
