package ids.results;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import software.amazon.awssdk.core.exception.SdkException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class ResultsHttp {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    record Listing(List<PredictionStore.Result> results, String nextCursor) {}

    static HttpServer start(PredictionStore store, int port) throws IOException {
        return start(store, new InetSocketAddress("127.0.0.1", port));
    }

    static HttpServer start(PredictionStore store, InetSocketAddress address) throws IOException {
        var server = HttpServer.create(address, 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                try {
                    handle(exchange, store);
                } catch (IllegalArgumentException e) {
                    respond(exchange, 400, Map.of("error", e.getMessage()));
                } catch (SdkException e) {
                    System.err.println("Result lookup failed: " + e.getClass().getSimpleName());
                    respond(exchange, 503, Map.of("error", "Results store unavailable"));
                }
            }
        });
        server.start();
        return server;
    }

    private static void handle(HttpExchange exchange, PredictionStore store) throws IOException {
        var uri = exchange.getRequestURI();
        if ("/replay".equals(uri.getRawPath()) && ReplayPanel.enabled()) {
            ReplayPanel.handle(exchange, store);
            return;
        }
        if ("/health".equals(uri.getRawPath()) && "GET".equals(exchange.getRequestMethod())) {
            respond(exchange, 200, Map.of("status", "up"));
            return;
        }
        if (uri.getRawPath().equals("/") || uri.getRawPath().equals("/dashboard.css")) {
            Dashboard.handle(exchange, store);
            return;
        }
        String[] path = uri.getRawPath().split("/", -1);
        if ((path.length != 4 && path.length != 5) || !"runs".equals(path[1]) || !"results".equals(path[3])) {
            respond(exchange, 404, Map.of("error", "Unknown path"));
            return;
        }
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            respond(exchange, 405, Map.of("error", "Use GET to read results"));
            return;
        }
        String runId = segment(path[2]);
        if (path.length == 5) {
            var row = store.get(runId, segment(path[4]));
            if (row.isPresent()) respond(exchange, 200, row.get());
            else respond(exchange, 404, Map.of("error", "Prediction not found"));
            return;
        }
        Map<String, String> params = new HashMap<>();
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            for (String pair : uri.getRawQuery().split("&", -1)) {
                String[] parts = pair.split("=", 2);
                if (parts.length != 2 || !(parts[0].equals("limit") || parts[0].equals("cursor"))
                        || params.putIfAbsent(parts[0], segment(parts[1])) != null) {
                    throw new IllegalArgumentException("Expected one limit and/or cursor");
                }
            }
        }
        int limit;
        try {
            limit = Integer.parseInt(params.getOrDefault("limit", "50"));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }
        var page = store.recent(runId, limit, parseCursor(params.get("cursor")));
        respond(exchange, 200, new Listing(page.results(), encodeCursor(page.next())));
    }

    static String encodeCursor(PredictionStore.Position position) throws IOException {
        return position == null ? null : Base64.getUrlEncoder().withoutPadding()
                .encodeToString(JSON.writeValueAsBytes(position));
    }

    static PredictionStore.Position parseCursor(String cursor) {
        if (cursor == null) return null;
        try {
            var position = JSON.readValue(Base64.getUrlDecoder().decode(cursor), PredictionStore.Position.class);
            if (position != null) return position;
        } catch (IOException | IllegalArgumentException ignored) {
            // Treat invalid base64 and invalid cursor JSON as one client error.
        }
        throw new IllegalArgumentException("Invalid results cursor");
    }

    private static String segment(String raw) {
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static void respond(HttpExchange exchange, int code, Object value) throws IOException {
        byte[] body = JSON.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(code, body.length);
        exchange.getResponseBody().write(body);
    }
}
