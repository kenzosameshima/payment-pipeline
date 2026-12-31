package com.example.httpsecurity;

import com.example.httpsecurity.test.TestTokens;
import com.example.httpsecurity.testapp.SecuredTestApplication;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.example.httpsecurity.test.TestTokens.as;
import static com.example.httpsecurity.test.TestTokens.claims;
import static com.example.httpsecurity.test.TestTokens.sign;
import static com.example.httpsecurity.test.TestTokens.withToken;
import static org.assertj.core.api.Assertions.assertThat;

/** What every service gets from the library, over real HTTP and with the real token verification. */
@SpringBootTest(classes = SecuredTestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.endpoints.web.exposure.include=health,info,prometheus", "management.endpoint.health.probes.enabled=true"})
@AutoConfigureObservability
class HttpSecurityTest {

    @Autowired
    private TestRestTemplate anonymous;

    // ---- who the caller is ---------------------------------------------------------------------------------------

    @Test
    void refusesARequestWithoutAToken() {
        ResponseEntity<String> response = get(anonymous, "/api/things");

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE)).as("no session").isNull();
    }

    @Test
    void acceptsAValidTokenAndTellsTheControllerWhoseItIs() {
        assertThat(get(as(anonymous, "alice", "things:read"), "/api/things").getBody()).isEqualTo("alice operator=false");
        assertThat(get(as(anonymous, "olga", "things:operate"), "/api/things").getBody()).isEqualTo("olga operator=true");
    }

    @Test
    void refusesEveryTokenThatCannotBeTrusted() {
        Date past = Date.from(Instant.now().minus(Duration.ofMinutes(5)));
        Map<String, String> tokens = Map.ofEntries(
                Map.entry("signed with another key", sign(valid().build(), TestTokens.newKeyPair())),
                Map.entry("not signed at all", new PlainJWT(valid().build()).serialize()),
                Map.entry("expired", sign(valid().expirationTime(past).build())),
                Map.entry("without an expiry", sign(valid().expirationTime(null).build())),
                Map.entry("from another issuer", sign(valid().issuer("https://elsewhere.test").build())),
                Map.entry("without an issuer", sign(valid().issuer(null).build())),
                Map.entry("for another audience", sign(valid().audience("another-api").build())),
                Map.entry("without an audience", sign(valid().audience((String) null).build())),
                Map.entry("without a subject", sign(valid().subject(null).build())),
                Map.entry("with a blank subject", sign(valid().subject(" ").build())),
                Map.entry("with a subject longer than the services store", sign(valid().subject("s".repeat(256)).build())),
                Map.entry("with a line break in the subject", sign(valid().subject("alice\r\nERROR forged line").build())),
                Map.entry("with a control character in the subject", sign(valid().subject("ali\u0000ce").build())),
                Map.entry("with a delete character in the subject", sign(valid().subject("alice\u007f").build())),
                Map.entry("with a C1 control character in the subject", sign(valid().subject("alice\u0085").build())),
                Map.entry("not a token", "nonsense"));

        assertRefused(tokens);
    }

    /** Not control characters, but they too can make a line of a log or a history look like something else. */
    @Test
    void refusesASubjectThatBreaksOrReordersTheTextAroundIt() {
        Map<String, String> tokens = new HashMap<>();
        for (char character : "\u2028\u2029\u061C\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069".toCharArray()) {
            tokens.put("with U+%04X in the subject".formatted((int) character), sign(valid().subject("ali" + character + "ce").build()));
        }

        assertRefused(tokens);
    }

    @Test
    void acceptsASubjectInAnyScript() {
        for (String subject : List.of("José da Silva", "李小龍", "مريم", "שרה")) {
            String token = sign(valid().subject(subject).build());

            assertThat(get(withToken(anonymous, token), "/api/things").getStatusCode().value()).as(subject).isEqualTo(200);
        }
    }

    private void assertRefused(Map<String, String> tokens) {
        tokens.forEach((what, token) -> {
            ResponseEntity<String> response = get(withToken(anonymous, token), "/api/things");

            assertThat(response.getStatusCode().value()).as(what).isEqualTo(401);
            assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).as("%s: the reason is not given away", what)
                    .isEqualTo("Bearer error=\"invalid_token\"");
            assertThat(response.getBody()).as(what).doesNotContainIgnoringCase("jwt").doesNotContain("elsewhere").doesNotContain("Exception");
        });
    }

    @Test
    void acceptsATokenThatNamesSeveralAudiences() {
        String token = sign(valid().audience(List.of("another-api", TestTokens.AUDIENCE)).build());

        assertThat(get(withToken(anonymous, token), "/api/things").getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void doesNotReadATokenFromTheAddress() {
        String token = TestTokens.token("alice", "things:read");

        assertThat(get(anonymous, "/api/things?access_token=" + token).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void aCallerCannotNameItselfInTheRequest() {
        String path = "/api/things?subject=bob&scopes=things:operate&caller.subject=bob";

        assertThat(get(as(anonymous, "alice", "things:read"), path).getBody()).isEqualTo("alice operator=false");
    }

    // ---- what the caller may do ----------------------------------------------------------------------------------

    @Test
    void refusesATokenWithoutTheScope() {
        ResponseEntity<String> response = get(as(anonymous, "alice", "things:write"), "/api/things");

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer error=\"insufficient_scope\"");
        assertThat(response.getBody()).as("the scope that is missing is not named").doesNotContain("things:read");
    }

    @Test
    void acceptsAWriteWithoutASessionOrACsrfToken() {
        ResponseEntity<String> response = as(anonymous, "alice", "things:write").postForEntity("/api/things", null, String.class);

        assertThat(response.getBody()).isEqualTo("written by alice");
    }

    @Test
    void deniesWhatNobodyWroteARuleFor() {
        TestRestTemplate alice = as(anonymous, "alice", "things:read", "things:write", "things:operate", "metrics:read");

        for (String path : List.of("/api/forgotten", "/actuator/info", "/actuator", "/error", "/login", "/logout", "/nowhere")) {
            assertThat(get(anonymous, path).getStatusCode().value()).as("%s without a token", path).isEqualTo(401);
            assertThat(get(alice, path).getStatusCode().value()).as("%s with every scope there is", path).isEqualTo(403);
        }
        assertThat(alice.exchange("/api/things", HttpMethod.DELETE, null, String.class).getStatusCode().value())
                .as("another method on a route that has a rule").isEqualTo(403);
        assertThat(anonymous.postForEntity("/logout", null, String.class).getStatusCode().value()).isEqualTo(401);
    }

    // ---- operations ----------------------------------------------------------------------------------------------

    @Test
    void healthIsPublicAndMetricsNeedTheirScope() {
        assertThat(get(anonymous, "/actuator/health").getStatusCode().value()).isEqualTo(200);
        assertThat(get(anonymous, "/actuator/health/readiness").getStatusCode().value()).isEqualTo(200);

        assertThat(get(anonymous, "/actuator/prometheus").getStatusCode().value()).isEqualTo(401);
        assertThat(get(as(anonymous, "alice", "things:read"), "/actuator/prometheus").getStatusCode().value()).isEqualTo(403);
        assertThat(get(as(anonymous, "prometheus", "metrics:read"), "/actuator/prometheus").getBody()).contains("jvm_memory_used_bytes");
    }

    @Test
    void healthIsPublicOnlyForReading() {
        TestRestTemplate alice = as(anonymous, "alice", "things:read", "things:write", "things:operate", "metrics:read");

        for (String path : List.of("/actuator/health", "/actuator/health/readiness")) {
            for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.HEAD)) {
                assertThat(anonymous.exchange(path, method, null, String.class).getStatusCode().value())
                        .as("%s %s without a token", method, path).isEqualTo(200);
            }
            for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE)) {
                assertThat(anonymous.exchange(path, method, null, String.class).getStatusCode().value())
                        .as("%s %s without a token", method, path).isEqualTo(401);
                assertThat(alice.exchange(path, method, null, String.class).getStatusCode().value())
                        .as("%s %s with every scope there is", method, path).isEqualTo(403);
            }
        }
    }

    // ---- headers -------------------------------------------------------------------------------------------------

    @Test
    void everyResponseTellsABrowserToDoNothingWithIt() {
        for (ResponseEntity<String> response : List.of(
                get(as(anonymous, "alice", "things:read"), "/api/things"),
                get(as(anonymous, "alice", "things:read"), "/api/missing"),
                get(anonymous, "/api/things"),
                get(anonymous, "/actuator/health"))) {
            HttpHeaders headers = response.getHeaders();
            String status = response.getStatusCode().toString();

            assertThat(headers.getFirst("Referrer-Policy")).as(status).isEqualTo("no-referrer");
            assertThat(headers.getFirst("Content-Security-Policy")).as(status).isEqualTo("default-src 'none'; frame-ancestors 'none'");
            assertThat(headers.getFirst("X-Content-Type-Options")).as(status).isEqualTo("nosniff");
            assertThat(headers.getFirst("X-Frame-Options")).as(status).isEqualTo("DENY");
            assertThat(headers.getFirst(HttpHeaders.CACHE_CONTROL)).as(status).contains("no-store");
        }
    }

    // ---- errors --------------------------------------------------------------------------------------------------

    @Test
    void refusalsLookLikeTheServicesOtherErrors() {
        String notFound = get(as(anonymous, "alice", "things:read"), "/api/missing").getBody();
        String unauthenticated = get(anonymous, "/api/things").getBody();

        assertThat(notFound).contains("\"status\":404", "\"error\":\"Not Found\"", "\"path\":\"/api/missing\"");
        assertThat(unauthenticated).contains("\"status\":401", "\"error\":\"Unauthorized\"", "\"path\":\"/api/things\"");
    }

    /** A scraper asks for plain text, which no error body can be written as. */
    @Test
    void keepsTheStatusWhenTheClientAcceptsNoErrorBody() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.TEXT_PLAIN));

        ResponseEntity<String> response = anonymous.exchange("/actuator/prometheus", HttpMethod.GET, new HttpEntity<>(headers), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
    }

    private static JWTClaimsSet.Builder valid() {
        return claims("alice", "things:read");
    }

    private static ResponseEntity<String> get(TestRestTemplate http, String path) {
        return http.getForEntity(path, String.class);
    }
}
