package ids.cloud;

import ids.model.IdsModel;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The detection worker (Member 2). Many copies of this run as containers on ECS Fargate.
 *
 * Loop: take up to 10 records from the SQS queue -> classify them with Member 1's model -> write each result to
 * DynamoDB -> delete the records from the queue.
 *
 * Fault tolerance: a record is only deleted from the queue after its result is saved. If this worker crashes,
 * or a record cannot be read or saved, the record is not deleted, so it reappears after the queue's visibility
 * timeout and another worker tries again. After 3 failed tries SQS moves it to the dead-letter queue.
 *
 * Results use the same table layout as Member 3's results-api (ids.results.PredictionStore): key runId + recordId,
 * fields modelVersion, predictedClass, alert, storedAtMillis. A record that is already saved is not overwritten,
 * so a repeat delivery from SQS never creates a duplicate.
 *
 * Settings come from environment variables (set by Terraform in the ECS task definition):
 *   QUEUE_URL      the SQS queue to read                      (required)
 *   TABLE_NAME     the DynamoDB results table                 (required)
 *   AWS_REGION     default eu-west-2
 *   MODEL_VERSION  stored with every result                   default selected-features
 *   MODEL_BUCKET   S3 bucket to download the model from       (optional; else MODEL_PATH is used)
 *   MODEL_KEY      key of the model in that bucket            default models/ids-model.bin
 *   MODEL_PATH     local model file                           default models/ids-model.bin
 */
public final class Worker {

    private final SqsClient sqs;
    private final DynamoDbClient dynamo;
    private final Map<String, IdsModel> models;
    private final String queueUrl;
    private final String table;
    private final String modelVersion;
    private final String workerId;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private long processed, repeats, failed;

    Worker(SqsClient sqs, DynamoDbClient dynamo, IdsModel model, String queueUrl, String table,
           String modelVersion, String workerId) {
        this(sqs, dynamo, Map.of(modelVersion, model), queueUrl, table, modelVersion, workerId);
    }

    Worker(SqsClient sqs, DynamoDbClient dynamo, Map<String, IdsModel> models, String queueUrl, String table,
           String modelVersion, String workerId) {
        this.sqs = sqs; this.dynamo = dynamo; this.models = Map.copyOf(models); this.queueUrl = queueUrl;
        this.table = table; this.modelVersion = modelVersion; this.workerId = workerId;
    }

    public static void main(String[] args) throws Exception {
        String queueUrl = required("QUEUE_URL");
        String table = required("TABLE_NAME");
        Region region = Region.of(env("AWS_REGION", "eu-west-2"));

        SqsClient sqs = SqsClient.builder().region(region).build();
        DynamoDbClient dynamo = DynamoDbClient.builder().region(region).build();
        String version = env("MODEL_VERSION", "selected-features");
        Map<String, IdsModel> models = new HashMap<>();
        models.put(version, loadModel(region, env("MODEL_KEY", "models/ids-model.bin"), System.getenv("MODEL_SHA256")));
        if (System.getenv("SECOND_MODEL_KEY") != null) {
            String other = required("SECOND_MODEL_VERSION");
            if (other.equals(version)) throw new IllegalArgumentException("Expected two different models");
            models.put(other, loadModel(region, required("SECOND_MODEL_KEY"), required("SECOND_MODEL_SHA256")));
        }
        models.forEach((name, model) -> log("Loaded " + name + " with " + model.usedColumns().size() + " columns"));
        Worker w = new Worker(sqs, dynamo, models, queueUrl, table, version, hostName());

        // ECS sends SIGTERM when it stops a task (for example when autoscaling removes a worker).
        // Finish the current batch, then exit, so no record is half-processed.
        Thread mainThread = Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log("Stop requested, finishing the current batch");
            w.running.set(false);
            try { mainThread.join(25_000); } catch (InterruptedException ignored) { }
        }));

        w.run();
        log("Stopped. Processed " + w.processed + ", repeats " + w.repeats + ", failed " + w.failed);
    }

    /** The main loop. */
    void run() {
        log("Worker " + workerId + " reading " + queueUrl);
        long lastReport = System.currentTimeMillis(), lastCount = 0;
        while (running.get()) {
            List<Message> batch;
            try {
                // Long polling: wait up to 20 s for messages instead of asking again and again (cheaper).
                // SentTimestamp = when the record entered the queue, used to measure latency.
                batch = sqs.receiveMessage(r -> r.queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(20)
                                .messageSystemAttributeNames(MessageSystemAttributeName.SENT_TIMESTAMP))
                           .messages();
            } catch (Exception e) {
                log("Could not read the queue: " + e.getMessage());
                sleep(5_000);
                continue;
            }
            if (!batch.isEmpty()) processBatch(batch);

            long now = System.currentTimeMillis();
            if (now - lastReport >= 60_000) {
                log(String.format("%d records in the last minute (%.1f per second), %d total, %d repeats, %d failed",
                        processed - lastCount, (processed - lastCount) * 1000.0 / (now - lastReport), processed, repeats, failed));
                lastReport = now; lastCount = processed;
            }
        }
    }

    private String versionOf(RecordMessage record) {
        return record.modelVersion() == null ? modelVersion : record.modelVersion();
    }

    /** Classify one batch and save the results. Only records whose result was saved are deleted from the queue. */
    void processBatch(List<Message> batch) {
        // 1. Read each message. A broken message is left on the queue (it will end in the dead-letter queue).
        List<Message> okMessages = new ArrayList<>();
        List<RecordMessage> records = new ArrayList<>();
        for (Message m : batch) {
            try {
                var record = RecordMessage.parse(m.body());
                if (!models.containsKey(versionOf(record))) throw new IllegalArgumentException("Model not loaded");
                records.add(record);
                okMessages.add(m);
            } catch (IllegalArgumentException e) {
                failed++;
                log("Bad message " + m.messageId() + ": " + e.getMessage());
            }
        }
        if (records.isEmpty()) return;

        // 2. Classify. predictAll is fastest; if one record breaks it, fall back to one at a time.
        List<String> verdicts = classify(records);

        // 3. Save each result, then delete the saved ones from the queue.
        List<DeleteMessageBatchRequestEntry> done = new ArrayList<>();
        for (int i = 0; i < records.size(); i++) {
            if (verdicts.get(i) == null) { failed++; continue; }
            Message m = okMessages.get(i);
            try {
                if (save(records.get(i), verdicts.get(i), queuedAt(m))) processed++; else repeats++;
                done.add(DeleteMessageBatchRequestEntry.builder().id(Integer.toString(i)).receiptHandle(m.receiptHandle()).build());
            } catch (Exception e) {
                failed++;
                log("Could not save " + records.get(i).recordId() + ": " + e.getMessage());
            }
        }
        if (!done.isEmpty()) {
            try {
                sqs.deleteMessageBatch(r -> r.queueUrl(queueUrl).entries(done));
            } catch (Exception e) {
                // Not fatal: the records come back, and save() sees they are already stored.
                log("Could not delete from the queue: " + e.getMessage());
            }
        }
    }

    /** Returns one verdict per record, or null for a record the model could not read. */
    List<String> classify(List<RecordMessage> records) {
        // A single SQS batch can contain several replays. Keep the original order for acknowledgements.
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < records.size(); i++) {
            groups.computeIfAbsent(versionOf(records.get(i)), key -> new ArrayList<>()).add(i);
        }
        List<String> results = new ArrayList<>(Collections.nCopies(records.size(), null));
        groups.forEach((version, indices) -> {
            var batch = indices.stream().map(records::get).toList();
            var labels = predict(models.get(version), batch);
            for (int i = 0; i < indices.size(); i++) results.set(indices.get(i), labels.get(i));
        });
        return results;
    }

    private List<String> predict(IdsModel model, List<RecordMessage> records) {
        List<Map<String, String>> raw = new ArrayList<>(records.size());
        for (RecordMessage r : records) raw.add(r.features());
        try {
            return model.predictAll(raw);
        } catch (RuntimeException batchError) {
            List<String> out = new ArrayList<>(records.size());
            for (RecordMessage r : records) {
                try {
                    out.add(model.predict(r.features()));
                } catch (RuntimeException e) {
                    log("Model could not read " + r.recordId() + ": " + e.getMessage());
                    out.add(null);
                }
            }
            return out;
        }
    }

    /**
     * Writes one result in Member 3's layout, plus three extra fields for the measurements (queuedAtMillis,
     * latencyMs, worker). Returns false if this record was already stored (a repeat delivery): the first result
     * is kept and nothing is overwritten.
     */
    private boolean save(RecordMessage r, String verdict, long queuedAt) {
        long storedAt = System.currentTimeMillis();
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("runId", s(r.runId()));
        item.put("recordId", s(r.recordId()));
        item.put("modelVersion", s(versionOf(r)));
        item.put("predictedClass", s(verdict));
        item.put("alert", AttributeValue.builder().bool(IdsModel.isAttack(verdict)).build());
        item.put("storedAtMillis", n(storedAt));
        item.put("worker", s(workerId));
        if (queuedAt > 0) {
            item.put("queuedAtMillis", n(queuedAt));
            item.put("latencyMs", n(storedAt - queuedAt));
        }
        try {
            dynamo.putItem(p -> p.tableName(table).item(item).conditionExpression("attribute_not_exists(recordId)"));
            return true;
        } catch (ConditionalCheckFailedException alreadyStored) {
            return false;
        }
    }

    /** When SQS received the message (epoch ms), or 0 if not available. */
    private static long queuedAt(Message m) {
        String v = m.attributes().get(MessageSystemAttributeName.SENT_TIMESTAMP);
        try { return v == null ? 0 : Long.parseLong(v); } catch (NumberFormatException e) { return 0; }
    }

    // ---- start-up helpers ----

    /** Downloads the model from S3 if MODEL_BUCKET is set, otherwise uses the local file. */
    private static IdsModel loadModel(Region region, String key, String expected) throws Exception {
        String bucket = System.getenv("MODEL_BUCKET");
        if (bucket == null || bucket.isBlank()) return IdsModel.load(Path.of(env("MODEL_PATH", "models/ids-model.bin")));
        Path target = Files.createTempDirectory("model").resolve("ids-model.bin");
        try (S3Client s3 = S3Client.builder().region(region).build()) {
            s3.getObject(g -> g.bucket(bucket).key(key), ResponseTransformer.toFile(target));
        }
        log("Downloaded s3://" + bucket + "/" + key);
        if (expected != null) {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target));
            if (!HexFormat.of().formatHex(digest).equals(expected)) throw new IllegalStateException("Model checksum mismatch");
        }
        return IdsModel.load(target);
    }

    private static String required(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) throw new IllegalStateException("Set the environment variable " + name);
        return v;
    }
    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
    private static String hostName() {
        try { return InetAddress.getLocalHost().getHostName(); } catch (Exception e) { return "worker-" + UUID.randomUUID(); }
    }
    private static AttributeValue s(String v) { return AttributeValue.builder().s(v).build(); }
    private static AttributeValue n(long v) { return AttributeValue.builder().n(Long.toString(v)).build(); }
    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    static void log(String msg) { System.out.println(java.time.Instant.now() + " " + msg); }
}
