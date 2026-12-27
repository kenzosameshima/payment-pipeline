package com.example.system.support;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;

/** One service's PostgreSQL server, which can be taken down alone. */
public final class Database {

    private final String name;
    private final PostgreSQLContainer<?> container;

    Database(String name) {
        this.name = name;
        this.container = new PostgreSQLContainer<>("postgres:16-alpine")
                .withDatabaseName(name)
                .withUsername(name + "_user")
                .withPassword(name + "_pass");
        container.setPortBindings(List.of(Ports.free() + ":5432"));
    }

    PostgreSQLContainer<?> container() {
        return container;
    }

    Map<String, String> settings() {
        return Map.of(
                "SPRING_DATASOURCE_URL", container.getJdbcUrl(),
                "SPRING_DATASOURCE_USERNAME", container.getUsername(),
                "SPRING_DATASOURCE_PASSWORD", container.getPassword());
    }

    public void kill() {
        Outage.begin(container, name + " database");
    }

    /** Starts the server again if it is down, and returns when it accepts connections. */
    public void start() {
        Outage.end(container, name + " database");
        await("the " + name + " database to accept connections").atMost(Duration.ofSeconds(60)).ignoreExceptions()
                .until(() -> count("SELECT 1") == 1);
    }

    /** For what no API shows, and for faults an operator could cause. Opens a connection for each statement. */
    public JdbcClient sql() {
        return JdbcClient.create(new DriverManagerDataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword()));
    }

    public long count(String query) {
        return sql().sql(query).query(Long.class).single();
    }
}
