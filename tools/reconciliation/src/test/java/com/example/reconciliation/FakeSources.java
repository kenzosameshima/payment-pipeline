package com.example.reconciliation;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** All sources in one HTTP server. It serves what the test puts in, two records to a page, in the order they were put in. */
final class FakeSources implements AutoCloseable {

    static final String ORDERS = "/api/v1/orders/export";
    static final String PAYMENTS = "/api/v1/payments/export";
    static final String ENTRIES = "/api/v1/ledger/entries";
    static final String BALANCES = "/api/v1/ledger/balances/check";
    static final String PROVIDER = "/v1/payments";
    static final String TOKEN = "header.claims.signature";

    private static final int PAGE = 2;

    private record Canned(int status, String body) {
    }

    /** Path, then record id, then the record as JSON. */
    private final Map<String, Map<String, String>> records = new HashMap<>();
    private final Map<String, Canned> canned = new HashMap<>();
    /** The paths asked for, without their queries. */
    final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    final List<String> tokensSeenByTheProvider = Collections.synchronizedList(new ArrayList<>());
    private final HttpServer server;

    FakeSources() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        server.createContext("/", this::handle);
        server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    FakeSources put(String path, String id, String json) {
        records.computeIfAbsent(path, key -> new LinkedHashMap<>()).put(id, json);
        return this;
    }

    /** Whatever is asked of this path gets this answer. */
    void answer(String path, int status, String body) {
        canned.put(path, new Canned(status, body));
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String token = exchange.getRequestHeaders().getFirst("Authorization");
            requests.add(path);
            Canned answer;
            if (canned.containsKey(path)) {
                answer = canned.get(path);
            } else if (path.equals(PROVIDER)) {
                tokensSeenByTheProvider.add(String.valueOf(token));
                answer = page(path, exchange.getRequestURI().getRawQuery());
            } else if (!("Bearer " + TOKEN).equals(token)) {
                answer = new Canned(401, "{}");
            } else if (path.equals(BALANCES)) {
                answer = new Canned(200, array(new ArrayList<>(records.getOrDefault(path, Map.of()).values())));
            } else {
                answer = page(path, exchange.getRequestURI().getRawQuery());
            }
            byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private Canned page(String path, String query) {
        Map<String, String> held = records.getOrDefault(path, Map.of());
        List<String> ids = new ArrayList<>(held.keySet());
        int from = 0;
        for (String parameter : query == null ? new String[0] : query.split("&")) {
            if (parameter.startsWith("after=")) {
                from = ids.indexOf(URLDecoder.decode(parameter.substring("after=".length()), StandardCharsets.UTF_8)) + 1;
                if (from == 0) {
                    return new Canned(400, "{}");
                }
            }
        }
        return new Canned(200, array(ids.subList(from, Math.min(from + PAGE, ids.size())).stream().map(held::get).toList()));
    }

    private static String array(List<String> elements) {
        return "[" + String.join(",", elements) + "]";
    }
}
