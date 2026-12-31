package com.example.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * A payment provider that is not one: it keeps payments in memory and moves no money. It has the parts of a real
 * provider that a caller has to get right: an idempotency key on every request, refusals, and faults on demand,
 * including the worst one, where the request succeeded and the answer was lost.
 *
 * <pre>
 * POST /v1/authorizations  {"paymentId", "amount", "currency"}   an amount of exactly 402 is refused
 * POST /v1/captures        {"paymentId"}
 * POST /v1/voids           {"paymentId"}
 * POST /v1/refunds         {"paymentId"}   the whole amount, once, of a captured payment
 * GET  /v1/payments/{id}   what the provider holds, and how many times it did each thing
 * GET  /v1/payments?after=&limit=   the same for all payments, in pages ordered by id
 * POST /simulator/faults   {"fault": "LOSE_RESPONSE", "count": 1}   for the next requests to /v1
 * GET  /health             the only one that needs no key
 * </pre>
 *
 * With an API key, every other request has to bring it as <code>Authorization: Bearer</code>.
 * State is lost on restart, idempotency keys included.
 */
public final class ProviderSimulator implements AutoCloseable {

    private static final BigDecimal REFUSED_AMOUNT = new BigDecimal("402");
    private static final int MAX_PAGE = 500;
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final int MAX_FAULTS_AT_ONCE = 1000;
    private static final int MAX_PENDING_FAULTS = 10_000;
    private static final int MAX_ID_LENGTH = 128;

    private static final String BEARER = "Bearer ";
    private static final Pattern API_KEY = Pattern.compile("[A-Za-z0-9._~+/=-]+");
    /** Plain digits only. An exponent makes a few characters stand for a number with millions of digits. */
    private static final Pattern AMOUNT = Pattern.compile("[0-9]{1,15}(\\.[0-9]{1,4})?");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    private static final class Held {
        String status = "NONE";
        String amount;
        String currency;
        int authorizations;
        int captures;
        int refunds;
        int voids;
    }

    private record Answer(int status, Object body) {
    }

    private record Remembered(String request, Answer answer) {
    }

    private final ObjectMapper json = new ObjectMapper();
    private final HttpServer server;
    /** Null if everybody may ask. */
    private final byte[] apiKey;
    private final boolean faultsEnabled;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    // All guarded by this.
    private final TreeMap<String, Held> payments = new TreeMap<>();
    private final Map<String, Remembered> answers = new HashMap<>();
    private final Deque<Fault> faults = new ArrayDeque<>();

    private ProviderSimulator(HttpServer server, String apiKey, boolean faultsEnabled) {
        this.server = server;
        this.apiKey = apiKey == null ? null : apiKey.getBytes(StandardCharsets.UTF_8);
        this.faultsEnabled = faultsEnabled;
    }

    /**
     * For a test that has the simulator to itself: it asks for no key, and faults can be added.
     *
     * @param port 0 for any free port
     */
    public static ProviderSimulator start(int port) {
        return start(port, null, true);
    }

    /**
     * @param port          0 for any free port
     * @param apiKey        what every request but the one for its health has to bring; null to ask for none
     * @param faultsEnabled whether faults can be added over HTTP
     */
    public static ProviderSimulator start(int port, String apiKey, boolean faultsEnabled) {
        if (apiKey != null && !API_KEY.matcher(apiKey).matches()) {
            throw new IllegalArgumentException("The API key is empty, or has characters that a bearer token cannot have");
        }
        try {
            ProviderSimulator simulator = new ProviderSimulator(HttpServer.create(new InetSocketAddress(port), 0), apiKey, faultsEnabled);
            simulator.server.setExecutor(simulator.threads);
            simulator.server.createContext("/", simulator::handle);
            simulator.server.start();
            return simulator;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** The next requests go wrong, one fault each, in this order. */
    public synchronized void failNext(Fault... next) {
        faults.addAll(List.of(next));
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Answer answer;
            try {
                answer = answer(exchange);
            } catch (JsonProcessingException | IllegalArgumentException ex) {
                answer = error(400, "The request is not valid");
            }
            if (answer == null) {
                return; // closing without an answer drops the connection
            }
            byte[] body = json.writeValueAsBytes(answer.body());
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(answer.status(), body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private Answer answer(HttpExchange exchange) throws IOException {
        String route = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
        if (route.equals("GET /health")) {
            return new Answer(200, Map.of("status", "UP"));
        }
        if (!isAllowed(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            return error(401, "The API key is missing or wrong");
        }
        if (route.equals("POST /simulator/faults") && !faultsEnabled) {
            return error(404, "Faults are turned off");
        }
        if (route.startsWith("GET /v1/payments/")) {
            return payment(route.substring("GET /v1/payments/".length()));
        }
        if (route.equals("GET /v1/payments")) {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            return page(query.getOrDefault("after", ""), Integer.parseInt(query.getOrDefault("limit", String.valueOf(MAX_PAGE))));
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            return error(413, "The request is larger than " + MAX_BODY_BYTES + " bytes");
        }
        JsonNode request = json.readTree(body);
        return switch (route) {
            case "POST /simulator/faults" -> addFaults(request);
            case "POST /v1/authorizations", "POST /v1/captures", "POST /v1/voids", "POST /v1/refunds" ->
                    operate(route, request, exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            default -> error(404, "No such route");
        };
    }

    /** Compares in constant time, so that how long a refusal takes says nothing about the key. */
    private boolean isAllowed(String authorization) {
        if (apiKey == null) {
            return true;
        }
        return authorization != null && authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())
                && MessageDigest.isEqual(apiKey, authorization.substring(BEARER.length()).getBytes(StandardCharsets.UTF_8));
    }

    private synchronized Answer addFaults(JsonNode request) {
        Fault fault = Fault.valueOf(request.path("fault").asText());
        JsonNode count = request.path("count");
        int added = count.isMissingNode() ? 1 : count.isIntegralNumber() && count.canConvertToInt() ? count.intValue() : 0;
        if (added < 1 || added > MAX_FAULTS_AT_ONCE) {
            return error(400, "count must be between 1 and " + MAX_FAULTS_AT_ONCE);
        }
        if (faults.size() + added > MAX_PENDING_FAULTS) {
            return error(400, "There can be at most " + MAX_PENDING_FAULTS + " pending faults");
        }
        faults.addAll(Collections.nCopies(added, fault));
        return new Answer(200, Map.of("pending", faults.size()));
    }

    private synchronized Answer operate(String route, JsonNode request, String key) {
        if (!isId(key)) {
            return error(400, "Idempotency-Key is required, with at most " + MAX_ID_LENGTH + " characters and no control characters");
        }
        String invalid = whatIsWrong(route, request);
        if (invalid != null) {
            return error(400, invalid);
        }
        Fault fault = faults.poll();
        if (fault == Fault.UNAVAILABLE) {
            return error(503, "Unavailable");
        }
        String asked = route + " " + request;
        Remembered before = answers.get(key);
        if (before != null && !before.request().equals(asked)) {
            return error(422, "The Idempotency-Key was used for another request");
        }
        Answer answer = before != null ? before.answer() : perform(route, request);
        if (answer.status() == 200) {
            answers.put(key, new Remembered(asked, answer));
        }
        return fault == Fault.LOSE_RESPONSE ? null : answer;
    }

    /** Null if nothing is. Checked before anything is done, so an invalid request leaves nothing behind and uses up no fault. */
    private static String whatIsWrong(String route, JsonNode request) {
        if (!isId(request.path("paymentId").asText())) {
            return "paymentId is required, with at most " + MAX_ID_LENGTH + " characters and no control characters";
        }
        if (!route.equals("POST /v1/authorizations")) {
            return null;
        }
        String amount = request.path("amount").asText();
        if (!AMOUNT.matcher(amount).matches() || new BigDecimal(amount).signum() == 0) {
            return "amount must be more than 0, with at most 15 digits before the point and 4 after it";
        }
        return CURRENCY.matcher(request.path("currency").asText()).matches() ? null : "currency must be three capital letters";
    }

    private static boolean isId(String text) {
        return text != null && !text.isBlank() && text.length() <= MAX_ID_LENGTH && text.chars().noneMatch(Character::isISOControl);
    }

    private Answer perform(String route, JsonNode request) {
        Held held = payments.computeIfAbsent(request.path("paymentId").asText(), id -> new Held());
        return switch (route) {
            case "POST /v1/authorizations" -> authorize(held, request);
            case "POST /v1/captures" -> capture(held);
            case "POST /v1/refunds" -> refund(held);
            default -> voidPayment(held);
        };
    }

    private Answer authorize(Held held, JsonNode request) {
        BigDecimal amount = new BigDecimal(request.path("amount").asText());
        if (!held.status.equals("NONE")) {
            return refused("The payment is already " + held.status);
        }
        if (amount.compareTo(REFUSED_AMOUNT) == 0) {
            return refused("The card was declined");
        }
        held.status = "AUTHORIZED";
        held.amount = amount.toPlainString();
        held.currency = request.path("currency").asText();
        held.authorizations++;
        return approved();
    }

    private Answer capture(Held held) {
        if (!held.status.equals("AUTHORIZED")) {
            return refused("There is no authorization to capture: the payment is " + held.status);
        }
        held.status = "CAPTURED";
        held.captures++;
        return approved();
    }

    private Answer refund(Held held) {
        if (!held.status.equals("CAPTURED")) {
            return refused("There is no capture to refund: the payment is " + held.status);
        }
        held.status = "REFUNDED";
        held.refunds++;
        return approved();
    }

    private Answer voidPayment(Held held) {
        if (held.status.equals("CAPTURED") || held.status.equals("REFUNDED")) {
            return refused("The payment is already " + held.status.toLowerCase(Locale.ROOT));
        }
        if (held.status.equals("AUTHORIZED")) {
            held.voids++;
        }
        held.status = "VOIDED";
        return approved();
    }

    private synchronized Answer payment(String paymentId) {
        Held held = payments.get(paymentId);
        return held == null ? error(404, "No such payment") : new Answer(200, describe(paymentId, held));
    }

    /** The payments after this id, which need not exist. An empty page is the end. */
    private synchronized Answer page(String after, int limit) {
        if (limit < 1 || limit > MAX_PAGE) {
            return error(400, "limit must be between 1 and " + MAX_PAGE);
        }
        return new Answer(200, payments.tailMap(after, false).entrySet().stream()
                .limit(limit)
                .map(entry -> describe(entry.getKey(), entry.getValue()))
                .toList());
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> query = new HashMap<>();
        for (String parameter : raw == null ? new String[0] : raw.split("&")) {
            String[] parts = parameter.split("=", 2);
            query.put(parts[0], parts.length == 1 ? "" : URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return query;
    }

    private static Map<String, Object> describe(String paymentId, Held held) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("paymentId", paymentId);
        body.put("status", held.status);
        body.put("amount", held.amount);
        body.put("currency", held.currency);
        body.put("authorizations", held.authorizations);
        body.put("captures", held.captures);
        body.put("refunds", held.refunds);
        body.put("voids", held.voids);
        return body;
    }

    private static Answer approved() {
        return new Answer(200, Map.of("result", "APPROVED", "reference", java.util.UUID.randomUUID().toString()));
    }

    /** A refusal is an answer, not a failure: asking again will not change it. */
    private static Answer refused(String reason) {
        return new Answer(200, Map.of("result", "REFUSED", "reason", reason));
    }

    private static Answer error(int status, String message) {
        return new Answer(status, Map.of("error", message));
    }
}
