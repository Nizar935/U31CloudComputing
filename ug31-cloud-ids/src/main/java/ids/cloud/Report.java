package ids.cloud;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.*;

/**
 * Measurement tool (Member 2): reads one run's results from DynamoDB after a load test and prints the numbers
 * for the report: records stored, latency (median, 95th percentile, max), throughput, workers used, alert share
 * and predicted classes.
 *
 *   run=load-test-1   (required: the run ID used by SendRecords or TrafficReplay)
 *   table=ug31-results   region=us-east-1
 *
 * Latency = time from the record entering the queue to its result being saved, so it includes waiting in the
 * queue. Throughput = records / (last saved - first queued). Use a new run ID for every test.
 */
public final class Report {
    public static void main(String[] args) {
        Map<String, String> a = new HashMap<>();
        for (String s : args) { int i = s.indexOf('='); if (i > 0) a.put(s.substring(0, i).trim(), s.substring(i + 1).trim()); }
        String runId = a.get("run");
        if (runId == null || runId.isBlank()) { System.err.println("Give run=RUN_ID"); System.exit(1); }
        String table = a.getOrDefault("table", "ug31-results");
        Region region = Region.of(a.getOrDefault("region", "us-east-1"));

        List<Long> latencies = new ArrayList<>();
        Set<String> workers = new TreeSet<>();
        Map<String, Integer> classes = new TreeMap<>();
        long first = Long.MAX_VALUE, last = 0;
        int count = 0, alerts = 0;

        try (DynamoDbClient db = DynamoDbClient.builder().region(region).build()) {
            var pages = db.queryPaginator(q -> q.tableName(table).keyConditionExpression("runId = :r")
                    .expressionAttributeValues(Map.of(":r", AttributeValue.builder().s(runId).build())));
            for (Map<String, AttributeValue> item : pages.items()) {
                count++;
                if (item.containsKey("latencyMs")) latencies.add(num(item, "latencyMs"));
                long queued = num(item, "queuedAtMillis");
                if (queued > 0) first = Math.min(first, queued);
                last = Math.max(last, num(item, "storedAtMillis"));
                if (item.containsKey("worker")) workers.add(item.get("worker").s());
                if (item.containsKey("alert") && Boolean.TRUE.equals(item.get("alert").bool())) alerts++;
                if (item.containsKey("predictedClass")) classes.merge(item.get("predictedClass").s(), 1, Integer::sum);
            }
        }

        if (count == 0) { System.out.println("No results for run " + runId + " in " + table); return; }
        Collections.sort(latencies);
        double secs = first == Long.MAX_VALUE ? 0 : (last - first) / 1000.0;
        System.out.println("Run:                 " + runId);
        System.out.println("Records stored:      " + count);
        if (!latencies.isEmpty()) {
            System.out.println("Latency median:      " + pct(latencies, 50) + " ms");
            System.out.println("Latency 95th pct:    " + pct(latencies, 95) + " ms");
            System.out.println("Latency max:         " + latencies.get(latencies.size() - 1) + " ms");
        }
        if (secs > 0) System.out.printf("Throughput:          %.1f records per second over %.1f s%n", count / secs, secs);
        System.out.println("Workers used:        " + workers.size());
        System.out.printf("Alerts:              %d (%.2f%%)%n", alerts, 100.0 * alerts / count);
        System.out.println("Predicted classes:   " + classes);
    }

    private static long num(Map<String, AttributeValue> item, String key) {
        AttributeValue v = item.get(key);
        return v == null || v.n() == null ? 0 : Long.parseLong(v.n());
    }

    /** Nearest-rank percentile of a sorted list. */
    static long pct(List<Long> sorted, int p) {
        int i = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(i, sorted.size() - 1)));
    }
}
