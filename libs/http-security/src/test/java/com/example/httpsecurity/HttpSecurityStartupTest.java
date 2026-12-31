package com.example.httpsecurity;

import com.example.httpsecurity.test.TestTokens;
import com.example.httpsecurity.testapp.SecuredTestApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.SecurityFilterChain;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A service that cannot verify tokens must not start: the alternative is one that is open, or refuses everybody. */
class HttpSecurityStartupTest {

    private static final String JWT = "--spring.security.oauth2.resourceserver.jwt.";

    @Test
    void startsWithAKeyAnIssuerAndTheDefaultAudience() {
        try (ConfigurableApplicationContext context = start()) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    @Test
    void startsWithAKeySetAddressInsteadOfAKey() {
        try (ConfigurableApplicationContext context = start(JWT + "public-key-location=", JWT + "jwk-set-uri=https://issuer.test/keys")) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    @Test
    void doesNotStartWithoutAKey() {
        assertThatThrownBy(() -> start(JWT + "public-key-location=")).hasStackTraceContaining("jwk-set-uri or").hasStackTraceContaining("public-key-location");
    }

    @Test
    void doesNotStartWithoutAnIssuer() {
        assertThatThrownBy(() -> start("--http-security.issuer=")).hasStackTraceContaining("http-security.issuer");
    }

    @Test
    void doesNotStartWithoutAnAudience() {
        assertThatThrownBy(() -> start("--http-security.audience=")).hasStackTraceContaining("http-security.audience");
    }

    /** Spring Boot would ignore the key without a word and look the issuer's keys up over the network. */
    @Test
    void doesNotStartWithAnIssuerUriThatWouldReplaceTheKey() {
        assertThatThrownBy(() -> start(JWT + "issuer-uri=https://issuer.test")).hasStackTraceContaining("issuer-uri");
    }

    /** The caller has done nothing wrong, so it is not told that its token is bad. */
    @Test
    void answersAServerErrorWhileTheKeySetCannotBeRead() {
        try (ConfigurableApplicationContext context = start(JWT + "public-key-location=", JWT + "jwk-set-uri=http://localhost:1/keys")) {
            TestRestTemplate http = new TestRestTemplate(new RestTemplateBuilder()
                    .rootUri("http://localhost:" + context.getEnvironment().getProperty("local.server.port")));

            ResponseEntity<String> response = TestTokens.as(http, "alice", "things:read").getForEntity("/api/things", String.class);

            assertThat(response.getStatusCode().value()).isEqualTo(500);
            assertThat(response.getBody()).doesNotContain("localhost").doesNotContain("Exception");
        }
    }

    /** Left alone, Spring Boot would add rules for the actuator's routes, whose way of finding them has CVE-2026-59414. */
    @Test
    void isTheOnlyOneThatMakesRules() {
        try (ConfigurableApplicationContext context = start()) {
            assertThat(context.getBeanNamesForType(SecurityFilterChain.class)).containsExactly("httpApiSecurity");
        }
    }

    private static ConfigurableApplicationContext start(String... arguments) {
        String[] all = Arrays.copyOf(arguments, arguments.length + 1);
        all[arguments.length] = "--server.port=0";
        return new SpringApplicationBuilder(SecuredTestApplication.class).run(all);
    }
}
