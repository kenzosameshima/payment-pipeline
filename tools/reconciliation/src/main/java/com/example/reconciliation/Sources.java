package com.example.reconciliation;

import com.example.reconciliation.Settings.Credential;
import com.example.reconciliation.Snapshot.Balance;
import com.example.reconciliation.Snapshot.LedgerEntry;
import com.example.reconciliation.Snapshot.Money;
import com.example.reconciliation.Snapshot.Order;
import com.example.reconciliation.Snapshot.OrderStatus;
import com.example.reconciliation.Snapshot.Payment;
import com.example.reconciliation.Snapshot.PaymentStatus;
import com.example.reconciliation.Snapshot.ProviderPayment;
import com.example.reconciliation.Snapshot.ProviderStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Reads everything there is from the services and the provider. All or nothing: whatever goes wrong, or is not
 * understood, ends the run with a {@link CannotRunException}, because a comparison of half the data proves nothing.
 */
final class Sources implements AutoCloseable {

    private static final int PAGE = 500;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(30);

    /** A record that is not as agreed. */
    private static final class MalformedException extends RuntimeException {
        MalformedException(String message) {
            super(message);
        }
    }

    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECT_TIMEOUT).build();
    private final Settings settings;

    Sources(Settings settings) {
        this.settings = settings;
    }

    /**
     * The provider comes first. What it holds has no timestamp, so if it were read last, a payment captured in between
     * would look settled there and long unchanged here. Read first, anything that happens afterwards shows in the
     * timestamps of the records that are read later.
     */
    Snapshot read() {
        List<ProviderPayment> held = pages(settings.provider, "/v1/payments", settings.providerApiKey, "paymentId", Sources::providerPayment);
        List<Balance> balances = balances();
        List<LedgerEntry> entries = pages(settings.ledger, "/api/v1/ledger/entries", settings.token, "paymentId", Sources::entry);
        List<Payment> payments = pages(settings.payments, "/api/v1/payments/export", settings.token, "id", Sources::payment);
        List<Order> orders = pages(settings.orders, "/api/v1/orders/export", settings.token, "id", Sources::order);
        return new Snapshot(orders, payments, entries, balances, held);
    }

    @Override
    public void close() {
        http.shutdownNow();
    }

    // ---- records -----------------------------------------------------------------------------------------------------

    private static Order order(JsonNode node) {
        return new Order(text(node, "id"), oneOf(OrderStatus.class, node), textOrNull(node, "paymentId"), money(node), time(node, "updatedAt"));
    }

    private static Payment payment(JsonNode node) {
        return new Payment(text(node, "id"), textOrNull(node, "orderId"), oneOf(PaymentStatus.class, node), money(node), time(node, "updatedAt"));
    }

    private static LedgerEntry entry(JsonNode node) {
        return new LedgerEntry(text(node, "paymentId"), money(node), amount(node, "refundedAmount"), time(node, "recordedAt"));
    }

    private static Balance balance(JsonNode node) {
        return new Balance(text(node, "currency"), amount(node, "total"), count(node, "entries"), amount(node, "entriesTotal"), count(node, "entriesCount"));
    }

    private static ProviderPayment providerPayment(JsonNode node) {
        ProviderStatus status = oneOf(ProviderStatus.class, node);
        boolean needsAmount = status == ProviderStatus.AUTHORIZED || status == ProviderStatus.CAPTURED || status == ProviderStatus.REFUNDED;
        Money money = !needsAmount && textOrNull(node, "amount") == null ? null : money(node);
        return new ProviderPayment(text(node, "paymentId"), status, money, count(node, "captures"), count(node, "refunds"));
    }

    // ---- fields ------------------------------------------------------------------------------------------------------

    private static String text(JsonNode node, String field) {
        String text = textOrNull(node, field);
        if (text == null || text.isBlank()) {
            throw new MalformedException(field + " is empty");
        }
        return text;
    }

    /** A field that may be null still has to be there: one that is missing means the two sides disagree on the format. */
    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() && !value.isNull()) {
            throw new MalformedException(field + " is missing or not a string");
        }
        return value.isNull() ? null : value.textValue();
    }

    private static Money money(JsonNode node) {
        return new Money(amount(node, "amount"), text(node, "currency"));
    }

    private static BigDecimal amount(JsonNode node, String field) {
        String text = text(node, field);
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException ex) {
            throw new MalformedException(field + " is not a number: " + text);
        }
    }

    private static long count(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new MalformedException(field + " is not a whole number");
        }
        return value.longValue();
    }

    private static Instant time(JsonNode node, String field) {
        String text = text(node, field);
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException ex) {
            throw new MalformedException(field + " is not a time: " + text);
        }
    }

    private static <E extends Enum<E>> E oneOf(Class<E> type, JsonNode node) {
        String status = text(node, "status");
        for (E known : type.getEnumConstants()) {
            if (known.name().equals(status)) {
                return known;
            }
        }
        throw new MalformedException("status is not one this tool knows: " + status);
    }

    // ---- requests ----------------------------------------------------------------------------------------------------

    private List<Balance> balances() {
        String path = "/api/v1/ledger/balances/check";
        List<Balance> balances = new ArrayList<>();
        for (JsonNode node : get(settings.ledger, path, "", settings.token)) {
            balances.add(understood(settings.ledger, path, node, Sources::balance));
        }
        return balances;
    }

    /**
     * Follows the pages until an empty one. The cursor is the last id received, whatever it is: what order ids are in is
     * the source's business. An id that comes twice means that the pages do not advance.
     */
    private <T> List<T> pages(URI source, String path, Credential credential, String idField, Function<JsonNode, T> record) {
        List<T> records = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        String after = null;
        while (true) {
            String query = "?limit=" + PAGE + (after == null ? "" : "&after=" + URLEncoder.encode(after, StandardCharsets.UTF_8));
            JsonNode page = get(source, path, query, credential);
            if (page.isEmpty()) {
                return records;
            }
            for (JsonNode node : page) {
                records.add(understood(source, path, node, record));
                after = node.get(idField).textValue();
                if (!ids.add(after)) {
                    throw new CannotRunException(source + path + " returned " + after + " twice");
                }
            }
        }
    }

    private static <T> T understood(URI source, String path, JsonNode node, Function<JsonNode, T> record) {
        try {
            return record.apply(node);
        } catch (MalformedException ex) {
            throw new CannotRunException(source + path + " returned a record that is not valid: " + ex.getMessage());
        }
    }

    private JsonNode get(URI source, String path, String query, Credential credential) {
        String where = source + path;
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(where + query)).header("Accept", "application/json");
        if (credential.value() != null) {
            request.header("Authorization", "Bearer " + credential.value());
        }
        HttpResponse<String> response = send(request.build(), where);
        if (response.statusCode() != 200) {
            throw new CannotRunException(where + " answered " + response.statusCode() + switch (response.statusCode()) {
                case 401 -> ": " + credential.setting() + " is not set, not valid, or has expired";
                case 403 -> ": " + credential.setting() + " lacks the scope";
                default -> "";
            });
        }
        try {
            JsonNode page = json.readTree(response.body());
            if (page.isArray()) {
                return page;
            }
        } catch (JsonProcessingException ex) {
            // refused below
        }
        throw new CannotRunException(where + " did not return a JSON array");
    }

    /** The wait covers the whole answer. The request's own timeout would end with the headers, and a stalled body never. */
    private HttpResponse<String> send(HttpRequest request, String where) {
        CompletableFuture<HttpResponse<String>> answer = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return answer.get(ANSWER_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException ex) {
            answer.cancel(true);
            throw new CannotRunException(where + " did not answer within " + ANSWER_TIMEOUT.toSeconds() + " s");
        } catch (ExecutionException ex) {
            throw new CannotRunException(where + " could not be read: " + ex.getCause());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new CannotRunException("interrupted while reading " + where);
        }
    }
}
