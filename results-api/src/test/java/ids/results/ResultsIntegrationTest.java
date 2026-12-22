package ids.results;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DYNAMODB_LOCAL_URL", matches = ".+")
class ResultsIntegrationTest {
    private static final String TABLE = "ug31-test-" + UUID.randomUUID();
    private static DynamoDbClient db;
    private static PredictionStore store;

    @BeforeAll static void open() {
        db = ResultsApp.localClient(System.getenv("DYNAMODB_LOCAL_URL"));
        PredictionStore.createTable(db, TABLE);
        store = new PredictionStore(db, TABLE);
    }

    @AfterAll static void close() {
        try { db.deleteTable(r -> r.tableName(TABLE)); } finally { db.close(); }
    }

    @Test void concurrentRedeliveryKeepsOnePredictionAndItsOriginalTimestamp() throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        try {
            Callable<PredictionStore.Result> write = () -> store.save("retry", "row:1", "forest-v1", "Normal");
            var saved = pool.invokeAll(List.of(write, write, write, write));
            var first = saved.get(0).get();
            assertFalse(first.alert());
            for (var receipt : saved) assertEquals(first, receipt.get());
            assertThrows(IllegalStateException.class, () -> store.save("retry", "row:1", "forest-v1", "DoS"));
            assertEquals(first, store.get("retry", "row:1").orElseThrow());
            assertEquals(1, store.recent("retry", 50, null).results().size());
            var other = store.save("rerun", "row:1", "forest-v2", "DoS");
            assertTrue(other.alert());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void readsAStoredPredictionAndPagesByTimeThroughTheHttpApi() throws Exception {
        String runId = "run+one";
        String[] ids = {"file/row:2", "file/row:10", "file/row:3"};
        for (int i = 0; i < ids.length; i++) {
            // Two records finish in the same millisecond.
            var clock = Clock.fixed(Instant.ofEpochMilli(1000 + Math.min(i, 1)), ZoneOffset.UTC);
            new PredictionStore(db, TABLE, clock).save(runId, ids[i], "test-model", "Generic");
        }
        store.save("unrelated", ids[0], "test-model", "Normal");
        var server = ResultsHttp.start(store, 0);
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var one = get(base + "/runs/run+one/results/file%2Frow:2");
            assertEquals(200, one.statusCode());
            var record = ResultsHttp.JSON.readValue(one.body(), PredictionStore.Result.class);
            assertEquals(ids[0], record.recordId());
            assertEquals("Generic", record.predictedClass());
            assertTrue(record.alert());
            assertEquals(404, get(base + "/runs/run+one/results/missing").statusCode());
            assertTrue(ResultsHttp.JSON.readTree(get(base + "/runs/missing/results").body()).get("results").isEmpty());

            Set<String> seen = new HashSet<>();
            String query = "?limit=1";
            long previous = Long.MAX_VALUE;
            for (int pages = 0; ; pages++) {
                assertTrue(pages <= ids.length, "Cursor did not advance");
                var reply = get(base + "/runs/run+one/results" + query);
                assertEquals(200, reply.statusCode(), reply.body());
                var page = ResultsHttp.JSON.readValue(reply.body(), ResultsHttp.Listing.class);
                assertTrue(page.results().size() <= 1);
                for (var row : page.results()) {
                    assertEquals(runId, row.runId());
                    assertTrue(seen.add(row.recordId()));
                    assertTrue(row.storedAtMillis() <= previous);
                    previous = row.storedAtMillis();
                }
                if (page.nextCursor() == null) break;
                query = "?limit=1&cursor=" + page.nextCursor();
                assertEquals(400, get(base + "/runs/unrelated/results" + query).statusCode());
            }
            assertEquals(Set.of(ids), seen);
        } finally {
            server.stop(0);
        }
    }

    private static HttpResponse<String> get(String url) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
