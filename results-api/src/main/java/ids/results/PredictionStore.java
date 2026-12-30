package ids.results;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The worker calls save after prediction. The dashboard service uses get and recent. */
public final class PredictionStore {
    static final String BY_TIME = "byStoredAt";
    private final DynamoDbClient db;
    private final String table;
    private final Clock clock;

    public record Result(String runId, String recordId, String modelVersion, String predictedClass,
                         boolean alert, long storedAtMillis) {}
    public record Position(String runId, String recordId, long storedAtMillis) {}
    public record Page(List<Result> results, Position next) {}
    record RunKey(String run, String record) {}
    record RunPage(List<String> runs, RunKey next) {}
    record SavedPairs(Map<String, Long> saved, RunKey next) {}

    // One representative record per run. Only scan on demand and limit work per page.
    SavedPairs savedPairs(RunKey after) {
        var scan = ScanRequest.builder().tableName(table).projectionExpression("runId, storedAtMillis")
                .filterExpression("recordId = :first")
                .expressionAttributeValues(Map.of(":first", text("heldout-42.csv:1")));
        if (after != null) {
            checkKey(after.run(), 2048, "runId");
            checkKey(after.record(), 1024, "recordId");
            scan.exclusiveStartKey(Map.of("runId", text(after.run()), "recordId", text(after.record())));
        }
        Map<String, Long> saved = new HashMap<>();
        for (int i = 0; i < 32; i++) {
            var page = db.scan(scan.build());
            for (var row : page.items()) {
                String id = row.get("runId").s();
                if (id.startsWith("all-features-h42-")) saved.put(id, Long.parseLong(row.get("storedAtMillis").n()));
            }
            var key = page.lastEvaluatedKey();
            if (key.isEmpty()) return new SavedPairs(saved, null);
            if (i == 31) return new SavedPairs(saved, new RunKey(key.get("runId").s(), key.get("recordId").s()));
            scan.exclusiveStartKey(key);
        }
        throw new IllegalStateException("Unexpected scan state");
    }

    RunPage browseRuns(RunKey after) {
        var request = ScanRequest.builder().tableName(table).projectionExpression("runId").limit(100);
        if (after != null) {
            checkKey(after.run(), 2048, "runId");
            checkKey(after.record(), 1024, "recordId");
            request.exclusiveStartKey(Map.of("runId", text(after.run()), "recordId", text(after.record())));
        }
        var reply = db.scan(request.build());
        var key = reply.lastEvaluatedKey();
        var runs = reply.items().stream().map(item -> item.get("runId").s()).distinct().sorted().toList();
        return new RunPage(runs, key.isEmpty() ? null : new RunKey(key.get("runId").s(), key.get("recordId").s()));
    }

    public PredictionStore(DynamoDbClient db, String table) {
        this(db, table, Clock.systemUTC());
    }

    PredictionStore(DynamoDbClient db, String table, Clock clock) {
        this.db = db;
        this.table = table;
        this.clock = clock;
    }

    public Result save(String runId, String recordId, String modelVersion, String predictedClass) {
        return save(runId, recordId, modelVersion, predictedClass, null);
    }

    Result save(String runId, String recordId, String modelVersion, String predictedClass, Long queuedAtMillis) {
        checkKey(runId, 2048, "runId");
        checkKey(recordId, 1024, "recordId");
        if (modelVersion == null || modelVersion.isBlank() || predictedClass == null || predictedClass.isBlank()) {
            throw new IllegalArgumentException("Supply both the model version and its predicted class");
        }
        Result result = new Result(runId, recordId, modelVersion, predictedClass,
                !predictedClass.equalsIgnoreCase("Normal"), clock.millis());
        var item = new HashMap<>(Map.of("runId", text(runId), "recordId", text(recordId),
                "modelVersion", text(modelVersion), "predictedClass", text(predictedClass),
                "alert", AttributeValue.fromBool(result.alert()), "storedAtMillis", number(result.storedAtMillis())));
        if (queuedAtMillis != null) {
            item.put("queuedAtMillis", number(queuedAtMillis));
            item.put("latencyMs", number(result.storedAtMillis() - queuedAtMillis));
        }
        try {
            db.putItem(r -> r.tableName(table).item(item).conditionExpression("attribute_not_exists(recordId)")
                    .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD));
            return result;
        } catch (ConditionalCheckFailedException duplicate) {
            Result previous = decode(duplicate.item());
            if (previous.modelVersion().equals(modelVersion) && previous.predictedClass().equals(predictedClass)) {
                return previous;
            }
            throw new IllegalStateException("A different prediction already exists for this run and record");
        }
    }

    Iterable<Map<String, AttributeValue>> reportRows(String runId) {
        checkKey(runId, 2048, "runId");
        return db.queryPaginator(r -> r.tableName(table).indexName(BY_TIME).keyConditionExpression("runId = :run")
                .expressionAttributeValues(Map.of(":run", text(runId))).consistentRead(true).limit(1000)
                .expressionAttributeNames(Map.of("#flag", "alert", "#worker", "worker"))
                .projectionExpression("recordId, modelVersion, predictedClass, #flag, queuedAtMillis, storedAtMillis, latencyMs, #worker")).items();
    }

    public Optional<Result> get(String runId, String recordId) {
        checkKey(runId, 2048, "runId");
        checkKey(recordId, 1024, "recordId");
        var item = db.getItem(r -> r.tableName(table).consistentRead(true)
                .key(Map.of("runId", text(runId), "recordId", text(recordId)))).item();
        return item.isEmpty() ? Optional.empty() : Optional.of(decode(item));
    }

    public Page recent(String runId, int limit, Position after) {
        return queryPage(runId, limit, after, false);
    }

    Position newerCursor(String runId, int limit, Position after) {
        return queryPage(runId, limit, after, true).next();
    }

    private Page queryPage(String runId, int limit, Position after, boolean ascending) {
        checkKey(runId, 2048, "runId");
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit must be between 1 and 100");
        var request = QueryRequest.builder().tableName(table).indexName(BY_TIME)
                .keyConditionExpression("runId = :run").expressionAttributeValues(Map.of(":run", text(runId)))
                .consistentRead(true).scanIndexForward(ascending).limit(limit);
        if (after != null) {
            if (!runId.equals(after.runId())) throw new IllegalArgumentException("Cursor belongs to another run");
            checkKey(after.recordId(), 1024, "cursor recordId");
            request.exclusiveStartKey(Map.of("runId", text(runId), "recordId", text(after.recordId()),
                    "storedAtMillis", number(after.storedAtMillis())));
        }
        var reply = db.query(request.build());
        var key = reply.lastEvaluatedKey();
        Position next = key.isEmpty() ? null : new Position(key.get("runId").s(), key.get("recordId").s(),
                Long.parseLong(key.get("storedAtMillis").n()));
        return new Page(reply.items().stream().map(PredictionStore::decode).toList(), next);
    }

    private static Result decode(Map<String, AttributeValue> row) {
        return new Result(row.get("runId").s(), row.get("recordId").s(), row.get("modelVersion").s(),
                row.get("predictedClass").s(), row.get("alert").bool(), Long.parseLong(row.get("storedAtMillis").n()));
    }

    private static void checkKey(String value, int maxBytes, String name) {
        if (value == null || value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException(name + " must be non-blank and fit within " + maxBytes + " UTF-8 bytes");
        }
    }

    private static AttributeValue text(String value) { return AttributeValue.fromS(value); }
    private static AttributeValue number(long value) { return AttributeValue.fromN(Long.toString(value)); }

    static void createTable(DynamoDbClient db, String table) {
        var runKey = KeySchemaElement.builder().attributeName("runId").keyType(KeyType.HASH).build();
        var recordKey = KeySchemaElement.builder().attributeName("recordId").keyType(KeyType.RANGE).build();
        var timeKey = KeySchemaElement.builder().attributeName("storedAtMillis").keyType(KeyType.RANGE).build();
        var byTime = LocalSecondaryIndex.builder().indexName(BY_TIME).keySchema(runKey, timeKey)
                .projection(p -> p.projectionType(ProjectionType.ALL)).build();
        try {
            db.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .keySchema(runKey, recordKey)
                    .attributeDefinitions(attribute("runId", ScalarAttributeType.S), attribute("recordId", ScalarAttributeType.S),
                            attribute("storedAtMillis", ScalarAttributeType.N))
                    .localSecondaryIndexes(byTime));
        } catch (ResourceInUseException exists) {
            // Reopening the same local table preserves earlier runs.
        }
        try (var waiter = db.waiter()) {
            waiter.waitUntilTableExists(r -> r.tableName(table)).matched().exception()
                    .ifPresent(error -> { throw new IllegalStateException("Table is unavailable", error); });
        }
    }

    private static AttributeDefinition attribute(String name, ScalarAttributeType type) {
        return AttributeDefinition.builder().attributeName(name).attributeType(type).build();
    }
}
