package ids.cloud;

import ids.data.UnswLoader;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResponse;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Test tool (Member 2): puts UNSW-NB15 records STRAIGHT onto the SQS queue, skipping API Gateway and the Lambda.
 * Use it to test the workers and autoscaling on their own, or to push load faster than one HTTP sender can.
 * For the full end-to-end path use Member 3's ids.replay.TrafficReplay with the API URL instead.
 * Sends the same message shape as the Lambda (see RecordMessage), in batches of 10.
 *
 *   queue=URL                      the queue URL (terraform output queue_url)       (required)
 *   unsw=../data/UNSW-NB15_4.csv   a raw UNSW-NB15 file                            (required)
 *   run=load-test-1                run ID stored with every result                  default load-test
 *   limit=10000                    how many records to send
 *   rate=200                       records per second (0 = as fast as possible)
 *   region=us-east-1
 */
public final class SendRecords {
    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (String s : args) { int i = s.indexOf('='); if (i > 0) a.put(s.substring(0, i).trim(), s.substring(i + 1).trim()); }
        if (!a.containsKey("queue") || !a.containsKey("unsw")) {
            System.err.println("Give queue=URL and unsw=FILE");
            System.exit(1);
        }
        String queueUrl = a.get("queue");
        Path file = Path.of(a.get("unsw"));
        String runId = a.getOrDefault("run", "load-test");
        int limit = Integer.parseInt(a.getOrDefault("limit", "10000"));
        double rate = Double.parseDouble(a.getOrDefault("rate", "200"));
        Region region = Region.of(a.getOrDefault("region", "us-east-1"));

        UnswLoader.Columns cols = UnswLoader.columns(file.toAbsolutePath().getParent().resolve("NUSW-NB15_features.csv"));
        String fileName = file.getFileName().toString();

        try (SqsClient sqs = SqsClient.builder().region(region).build();
             BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            long start = System.currentTimeMillis();
            int sent = 0, failed = 0, row = 0;
            List<SendMessageBatchRequestEntry> batch = new ArrayList<>(10);
            String line;
            while (sent + failed + batch.size() < limit && (line = in.readLine()) != null) {
                if (line.isBlank()) continue;
                row++;
                Map<String, String> features = UnswLoader.record(cols, line);
                features.remove("attack_cat");   // labels are never sent, as with the Lambda
                features.remove("Label");
                features.replaceAll((k, v) -> v.trim());
                String body = RecordMessage.toJson(runId, fileName + ":" + row, features);
                batch.add(SendMessageBatchRequestEntry.builder().id(Integer.toString(batch.size())).messageBody(body).build());
                if (batch.size() == 10) {
                    int ok = send(sqs, queueUrl, batch);
                    sent += ok; failed += batch.size() - ok; batch.clear();
                    pace(start, sent + failed, rate);
                    if ((sent + failed) % 1000 == 0) System.out.printf("%d sent%n", sent);
                }
            }
            if (!batch.isEmpty()) { int ok = send(sqs, queueUrl, batch); sent += ok; failed += batch.size() - ok; }
            double secs = (System.currentTimeMillis() - start) / 1000.0;
            System.out.printf("Run %s: sent %d records (%d failed) in %.1f s = %.1f per second%n",
                    runId, sent, failed, secs, sent / Math.max(secs, 0.001));
        }
    }

    /** Sends up to 10 messages in one request; returns how many were accepted. */
    private static int send(SqsClient sqs, String queueUrl, List<SendMessageBatchRequestEntry> batch) {
        try {
            SendMessageBatchResponse r = sqs.sendMessageBatch(b -> b.queueUrl(queueUrl).entries(batch));
            r.failed().forEach(f -> System.err.println("Failed: " + f.message()));
            return r.successful().size();
        } catch (Exception e) {
            System.err.println("Send failed: " + e.getMessage());
            return 0;
        }
    }

    /** Sleeps just enough to keep the average send rate at `rate` records per second. */
    private static void pace(long start, int done, double rate) throws InterruptedException {
        if (rate <= 0) return;
        long due = start + (long) (done * 1000.0 / rate);
        long wait = due - System.currentTimeMillis();
        if (wait > 0) Thread.sleep(wait);
    }
}
