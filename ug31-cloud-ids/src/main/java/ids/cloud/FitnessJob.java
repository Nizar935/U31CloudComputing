package ids.cloud;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Messages for parallel GOA-GA (Member 2).
 *
 * Job (coordinator -> fitness-jobs queue): score one feature subset.
 *   {"run":"goaga-...","batch":3,"index":7,"data":"goaga/<run>/data.bin.gz","mask":"0110...","w":0.01,
 *    "model":"smile","trees":10,"seed":42}
 * Result (worker -> fitness-results queue): its score.
 *   {"run":"goaga-...","batch":3,"index":7,"fitness":0.98,"accuracy":0.97,"seconds":4.2,"worker":"ip-10-..."}
 *
 * run + batch + index identify a job, so the coordinator can ignore leftovers from an earlier run and duplicates
 * (SQS can deliver a message more than once).
 */
public final class FitnessJob {
    private static final ObjectMapper JSON = new ObjectMapper();

    private FitnessJob() {}

    public record Job(String run, int batch, int index, String dataKey, String mask, double w, String model, int trees, long seed) {}

    public record Result(String run, int batch, int index, double fitness, double accuracy, double seconds, String worker) {}

    public static String toJson(Job j) {
        ObjectNode o = JSON.createObjectNode();
        o.put("run", j.run()); o.put("batch", j.batch()); o.put("index", j.index()); o.put("data", j.dataKey());
        o.put("mask", j.mask()); o.put("w", j.w()); o.put("model", j.model()); o.put("trees", j.trees()); o.put("seed", j.seed());
        return o.toString();
    }

    public static String toJson(Result r) {
        ObjectNode o = JSON.createObjectNode();
        o.put("run", r.run()); o.put("batch", r.batch()); o.put("index", r.index()); o.put("fitness", r.fitness());
        o.put("accuracy", r.accuracy()); o.put("seconds", r.seconds()); o.put("worker", r.worker());
        return o.toString();
    }

    public static Job parseJob(String body) {
        JsonNode o = read(body);
        String mask = text(o, "mask");
        if (!mask.matches("[01]+")) throw new IllegalArgumentException("mask must be 0s and 1s");
        return new Job(text(o, "run"), o.path("batch").asInt(-1), o.path("index").asInt(-1), text(o, "data"), mask,
                o.path("w").asDouble(Double.NaN), text(o, "model"), o.path("trees").asInt(0), o.path("seed").asLong(0));
    }

    public static Result parseResult(String body) {
        JsonNode o = read(body);
        return new Result(text(o, "run"), o.path("batch").asInt(-1), o.path("index").asInt(-1), o.path("fitness").asDouble(Double.NaN),
                o.path("accuracy").asDouble(Double.NaN), o.path("seconds").asDouble(0), o.path("worker").asText(""));
    }

    private static JsonNode read(String body) {
        try {
            JsonNode o = JSON.readTree(body);
            if (o == null || !o.isObject()) throw new IllegalArgumentException("not a JSON object");
            return o;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("not JSON: " + e.getMessage());
        }
    }

    private static String text(JsonNode o, String field) {
        String v = o.path(field).asText("");
        if (v.isBlank()) throw new IllegalArgumentException("missing " + field);
        return v;
    }
}
