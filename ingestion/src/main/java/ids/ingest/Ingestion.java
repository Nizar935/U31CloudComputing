package ids.ingest;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

final class Ingestion {
    static final int MAX_BODY_BYTES = 64 * 1024;
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> FEATURES = loadFeatures();

    @FunctionalInterface
    interface Queue {
        void send(String message) throws IOException;
    }

    record Reply(int status, String body) {}

    private final Queue queue;

    Ingestion(Queue queue) {
        this.queue = queue;
    }

    static Reply error(int status, String message) {
        return new Reply(status, JSON.createObjectNode().put("error", message).toString());
    }

    static Reply checkRoute(String method, String path, String contentType) {
        if (!"/records".equals(path)) return error(404, "Unknown path");
        if (!"POST".equals(method)) return error(405, "Use POST for /records");
        if (contentType == null || !"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].trim())) {
            return error(415, "Send application/json");
        }
        return null;
    }

    Reply accept(byte[] body) {
        if (body.length > MAX_BODY_BYTES) return error(413, "Record exceeds 64 KiB");
        JsonNode record;
        try {
            record = JSON.readTree(body);
        } catch (IOException e) {
            return error(400, "Invalid JSON");
        }
        if (record == null || !record.isObject() || record.size() != (record.has("modelVersion") ? 4 : 3)) {
            return error(400, "Send runId, recordId and features");
        }
        if (record.has("modelVersion") && !Set.of("all-features", "selected-features")
                .contains(record.path("modelVersion").asText(""))) {
            return error(400, "Unknown model version");
        }
        if (!isId(record.path("runId"), 2048)) {
            return error(400, "runId must be a non-blank string of at most 2048 UTF-8 bytes");
        }
        if (!isId(record.path("recordId"), 1024)) {
            return error(400, "recordId must be a non-blank string of at most 1024 UTF-8 bytes");
        }
        JsonNode features = record.path("features");
        if (!features.isObject() || features.size() != FEATURES.size()) {
            return error(400, "Expected the 47 traffic features without the dataset labels");
        }
        for (String name : FEATURES) {
            if (!features.path(name).isTextual()) return error(400, "Missing or non-text feature: " + name);
        }

        try {
            queue.send(record.toString());
        } catch (IOException e) {
            System.err.println("Queue submission failed: " + e.getClass().getSimpleName());
            return error(503, "Queue acceptance unconfirmed; retry with the same IDs");
        }
        ObjectNode receipt = JSON.createObjectNode();
        receipt.set("runId", record.get("runId"));
        receipt.set("recordId", record.get("recordId"));
        return new Reply(202, receipt.toString());
    }

    private static boolean isId(JsonNode value, int maxBytes) {
        return value.isTextual() && !value.textValue().isBlank()
                && value.textValue().getBytes(StandardCharsets.UTF_8).length <= maxBytes;
    }

    private static Set<String> loadFeatures() {
        Set<String> names = new LinkedHashSet<>();
        var stream = Objects.requireNonNull(Ingestion.class.getResourceAsStream("/NUSW-NB15_features.csv"),
                "Missing UNSW-NB15 feature guide");
        try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.ISO_8859_1))) {
            // Only the numbered rows matter; quoted descriptions can continue on the next line.
            for (String line; (line = reader.readLine()) != null;) {
                String[] fields = line.split(",", 3);
                if (fields.length < 3 || !fields[0].matches("[0-9]+")) continue;
                String name = fields[1].replace(" ", "");
                if (!name.equals("Label") && !name.equals("attack_cat")) names.add(name);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not read the UNSW-NB15 feature guide", e);
        }
        if (names.size() != 47) throw new IllegalStateException("Expected 47 traffic features");
        return Set.copyOf(names);
    }
}
