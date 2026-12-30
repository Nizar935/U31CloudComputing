package ids.cloud;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One traffic record as it travels through the SQS queue (Member 2).
 *
 * The message body is exactly what Member 3's ingestion Lambda puts on the queue (see ingestion/README.md and
 * ids.replay.TrafficReplay):
 * <pre>
 *   {"runId": "first-run",
 *    "recordId": "UNSW-NB15_1.csv:42",
 *    "features": {"srcip": "59.166.0.0", "proto": "tcp", "sbytes": "1540", ...}}     (the 47 traffic fields)
 * </pre>
 * {@code features} uses the raw UNSW-NB15 column names and raw text values, which is what
 * {@code IdsModel.predict} expects. The dataset labels are never sent (the Lambda rejects them).
 */
public record RecordMessage(String runId, String recordId, Map<String, String> features, String modelVersion) {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Reads a message body. Throws IllegalArgumentException if it is not a valid record message. */
    public static RecordMessage parse(String body) {
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (Exception e) {
            throw new IllegalArgumentException("not JSON: " + e.getMessage());
        }
        if (root == null || !root.isObject()) throw new IllegalArgumentException("body is not a JSON object");
        String runId = root.path("runId").asText("");
        String recordId = root.path("recordId").asText("");
        if (runId.isBlank()) throw new IllegalArgumentException("missing runId");
        if (recordId.isBlank()) throw new IllegalArgumentException("missing recordId");
        JsonNode f = root.path("features");
        if (!f.isObject() || f.isEmpty()) throw new IllegalArgumentException("missing features");

        Map<String, String> features = new LinkedHashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = f.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            features.put(e.getKey().replace(" ", "").trim(), e.getValue().isNull() ? "" : e.getValue().asText());
        }
        String version = root.has("modelVersion") ? root.path("modelVersion").asText("") : null;
        if (version != null && !version.equals("all-features") && !version.equals("selected-features")) {
            throw new IllegalArgumentException("Unknown model version");
        }
        return new RecordMessage(runId, recordId, features, version);
    }

    /** Builds a message body in the same shape (used by SendRecords to bypass the API when testing). */
    public static String toJson(String runId, String recordId, Map<String, String> features) {
        ObjectNode root = JSON.createObjectNode();
        root.put("runId", runId);
        root.put("recordId", recordId);
        ObjectNode f = root.putObject("features");
        features.forEach(f::put);
        return root.toString();
    }
}
