package com.example.inventory.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.redpanda.RedpandaContainer;

/** A real Kafka-compatible broker, the same image as docker-compose. */
@TestConfiguration(proxyBeanMethods = false)
public class RedpandaTestConfig {

    @Bean
    @ServiceConnection
    RedpandaContainer redpandaContainer() {
        return new RedpandaContainer("docker.redpanda.com/redpandadata/redpanda:v24.2.7");
    }
}
