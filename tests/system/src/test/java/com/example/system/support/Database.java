package com.example.system.support;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;

/** One service's PostgreSQL server, which can be taken down alone. */
public final class Database {

    /** The user the service logs in as, as in docker-compose.yml. */
    private static final String APP_PASSWORD = "app_pass";

    private final String name;
    private final String service;
    private final PostgreSQLContainer<?> container;

    Database(String name, String service) {
        this.name = name;
        this.service = service;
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
                "SPRING_DATASOURCE_USERNAME", appUser(),
                "SPRING_DATASOURCE_PASSWORD", APP_PASSWORD,
                "SPRING_FLYWAY_ENABLED", "false");
    }

    /** Creates the tables and the service's user, like the migration step in docker-compose.yml. */
    void migrate() {
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .locations("filesystem:../../services/" + service + "/src/main/resources/db/migration", "filesystem:../../database")
                .placeholders(Map.of("app_user", appUser(), "app_password", APP_PASSWORD))
                .load().migrate();
    }

    private String appUser() {
        return name + "_app";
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

    /** With the rights of the service, and nothing more. */
    public JdbcClient asTheService() {
        return JdbcClient.create(new DriverManagerDataSource(container.getJdbcUrl(), appUser(), APP_PASSWORD));
    }

    /** For what no API shows, and for faults an operator could cause: as the owner. Opens a connection for each statement. */
    public JdbcClient sql() {
        return JdbcClient.create(new DriverManagerDataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword()));
    }

    public long count(String query) {
        return sql().sql(query).query(Long.class).single();
    }
}
