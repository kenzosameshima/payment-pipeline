package com.example.ledger.api;

import com.example.httpsecurity.test.TestTokens;
import com.example.ledger.LedgerServiceApplication;
import com.example.ledger.support.PostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Who may read the ledger. What makes a token valid is tested in the http-security library. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.kafka.listener.auto-startup=false")
@AutoConfigureObservability
@Import(PostgresTestConfig.class)
class LedgerAccessTest {

    @Autowired
    private TestRestTemplate anonymous;

    @Test
    void balancesNeedTheScopeToReadTheLedger() {
        assertThat(status(anonymous, "/api/v1/ledger/balances")).isEqualTo(401);
        assertThat(status(TestTokens.withToken(anonymous, "nonsense"), "/api/v1/ledger/balances")).isEqualTo(401);
        assertThat(status(as(anonymous, "alice", "orders:read"), "/api/v1/ledger/balances")).isEqualTo(403);
        assertThat(status(as(anonymous, "auditor", "ledger:read"), "/api/v1/ledger/balances")).isEqualTo(200);
    }

    @Test
    void aRouteNobodyConfiguredIsDenied() {
        assertThat(status(anonymous, "/actuator/info")).isEqualTo(401);
        assertThat(status(as(anonymous, "auditor", "ledger:read", "metrics:read"), "/actuator/info")).isEqualTo(403);
    }

    @Test
    void healthIsPublicAndMetricsNeedTheirScope() {
        assertThat(status(anonymous, "/actuator/health/readiness")).isEqualTo(200);
        assertThat(status(anonymous, "/actuator/prometheus")).isEqualTo(401);
        assertThat(status(as(anonymous, "auditor", "ledger:read"), "/actuator/prometheus")).isEqualTo(403);
        assertThat(status(as(anonymous, "prometheus", "metrics:read"), "/actuator/prometheus")).isEqualTo(200);
    }

    @Test
    void aRefusalLooksLikeTheServicesOtherErrors() {
        ResponseEntity<String> response = anonymous.getForEntity("/api/v1/ledger/balances", String.class);

        assertThat(response.getBody()).contains("\"status\":401", "\"title\":\"Unauthorized\"", "\"instance\":\"/api/v1/ledger/balances\"");
        assertThat(as(anonymous, "alice", "orders:read").getForEntity("/api/v1/ledger/balances", String.class).getBody())
                .contains("\"status\":403", "\"title\":\"Forbidden\"", "\"instance\":\"/api/v1/ledger/balances\"");
    }

    /** Everything else it needs is there, so the key is what stops it. */
    @Test
    void theServiceDoesNotStartWithoutAKey() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(LedgerServiceApplication.class, PostgresTestConfig.class)
                .run("--server.port=0", "--spring.security.oauth2.resourceserver.jwt.public-key-location="))
                .hasStackTraceContaining("There is no key to verify tokens with");
    }

    private static int status(TestRestTemplate http, String path) {
        return http.getForEntity(path, String.class).getStatusCode().value();
    }
}
