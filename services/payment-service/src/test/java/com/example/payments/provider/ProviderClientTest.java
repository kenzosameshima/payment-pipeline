package com.example.payments.provider;

import com.example.payments.domain.Payment;
import com.example.payments.provider.ProviderOperation.Kind;
import com.example.payments.provider.ProviderOperation.Status;
import com.example.provider.ProviderSimulator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** How the service says to the provider who it is. */
class ProviderClientTest {

    private static final String KEY = "the-key";

    private final Payment payment = payment();

    @Test
    void theProviderAnswersOneWhoHasItsKey() {
        try (ProviderSimulator provider = ProviderSimulator.start(0, KEY, false)) {
            ProviderAnswer answer = client(properties(provider.url(), KEY)).send(authorization(), payment);

            assertThat(answer.approved()).isTrue();
        }
    }

    /** The money has not moved, but a key can be corrected: the operation has to be asked again and not be declined. */
    @ParameterizedTest
    @ValueSource(strings = {"", "another-key"})
    void beingTurnedAwayIsNotARefusal(String key) {
        try (ProviderSimulator provider = ProviderSimulator.start(0, KEY, false)) {
            assertThatThrownBy(() -> client(properties(provider.url(), key, key.isBlank())).send(authorization(), payment))
                    .isInstanceOf(ProviderNoAnswerException.class).hasMessageContaining("401").hasMessageNotContaining("another-key");
        }
    }

    @Test
    void refusesBlankKeyByDefault() {
        assertThatThrownBy(() -> properties("http://localhost", ""))
                .rootCause().isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payments.provider.api-key");
        assertThatThrownBy(() -> properties("http://localhost", "   "))
                .rootCause().isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payments.provider.api-key");
    }

    @Test
    void sendsNoEmptyKeyWhenUnauthenticatedIsAllowed() throws Exception {
        try (Recorder provider = new Recorder(200, null)) {
            client(properties(provider.url(), " ", true)).send(authorization(), payment);

            assertThat(provider.authorizations).containsExactly("null");
        }
    }

    /** Whoever the provider's address points to next has no business with the key, nor with the payment. */
    @ParameterizedTest
    @ValueSource(ints = {302, 307})
    void doesNotTakeTheKeyElsewhere(int redirect) throws Exception {
        try (Recorder elsewhere = new Recorder(200, null); Recorder provider = new Recorder(redirect, elsewhere.url())) {
            assertThatThrownBy(() -> client(properties(provider.url(), KEY)).send(authorization(), payment))
                    .isInstanceOf(ProviderNoAnswerException.class);

            assertThat(provider.authorizations).containsExactly("Bearer " + KEY);
            assertThat(elsewhere.authorizations).isEmpty();
        }
    }

    @Test
    void theKeyIsNotPrinted() {
        assertThat(properties("http://localhost", KEY).toString()).contains("http://localhost").doesNotContain(KEY);
        assertThatThrownBy(() -> properties("http://localhost", "sec\nret")).rootCause()
                .hasMessageContaining("payments.provider.api-key").hasMessageNotContaining("ret");
    }

    /** The names docker-compose.yml uses. */
    @Test
    void theKeyCanComeFromTheEnvironment() {
        ProviderProperties properties = new Binder(ConfigurationPropertySources.from(new SystemEnvironmentPropertySource("systemEnvironment",
                Map.of("PAYMENTS_PROVIDER_BASE_URL", "http://localhost", "PAYMENTS_PROVIDER_API_KEY", KEY))))
                .bind("payments.provider", Bindable.of(ProviderProperties.class)).get();

        assertThat(properties.apiKey()).isEqualTo(KEY);
    }

    private static ProviderClient client(ProviderProperties properties) {
        return new ProviderClient(properties, RestClient.builder());
    }

    private static ProviderProperties properties(String url, String key) {
        return properties(url, key, false);
    }

    private static ProviderProperties properties(String url, String key, boolean allowUnauthenticated) {
        return new Binder(new MapConfigurationPropertySource(Map.of(
                "payments.provider.base-url", url,
                "payments.provider.api-key", key,
                "payments.provider.allow-unauthenticated", String.valueOf(allowUnauthenticated))))
                .bind("payments.provider", Bindable.of(ProviderProperties.class)).get();
    }

    private ProviderOperation authorization() {
        return new ProviderOperation(UUID.randomUUID(), payment.getId(), Kind.AUTHORIZE, Status.PENDING, 1, null, null);
    }

    private static Payment payment() {
        Payment payment = new Payment();
        payment.setId(UUID.randomUUID());
        payment.setAmount(new BigDecimal("10.0000"));
        payment.setCurrency("USD");
        return payment;
    }

    /** Gives everybody the same answer and remembers what they said about themselves. */
    private static final class Recorder implements AutoCloseable {

        private static final byte[] APPROVED = "{\"result\":\"APPROVED\",\"reference\":\"r\"}".getBytes();

        final List<String> authorizations = new CopyOnWriteArrayList<>();
        private final HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);

        Recorder(int status, String location) throws java.io.IOException {
            server.createContext("/", exchange -> {
                try (exchange) {
                    authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
                    exchange.getRequestBody().readAllBytes();
                    if (location != null) {
                        exchange.getResponseHeaders().set("Location", location);
                    }
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(status, location == null ? APPROVED.length : -1);
                    if (location == null) {
                        exchange.getResponseBody().write(APPROVED);
                    }
                }
            });
            server.start();
        }

        String url() {
            return "http://localhost:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
