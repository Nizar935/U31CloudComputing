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

    @Test void navigatesSavedPairsRecordsAndPagesWithoutTypingIds() throws Exception {
        String pair = "h42-aabbccdd-eee-n60-r10";
        String all = "all-features-" + pair, selected = "selected-features-" + pair;
        for (int i = 1; i <= 60; i++) {
            var timed = new PredictionStore(db, TABLE, Clock.fixed(Instant.ofEpochMilli(5000 + 2L * i), ZoneOffset.UTC));
            timed.save(all, "heldout-42.csv:" + i, "all-features", "Normal", 5000L + i);
            timed.save(selected, "heldout-42.csv:" + i, "selected-features", "Generic", 5000L + i);
        }
        var server = ResultsHttp.start(store, 0);
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String list = get(base + "/?pairs=1").body();
            assertTrue(list.contains("href=\"/?compare=" + pair + "\""));
            assertTrue(list.contains("/?run=" + all) && list.contains("/?run=" + selected));
            assertEquals(400, get(base + "/?pairs=1&run=x").statusCode());
            String first = get(base + "/?run=" + all + "&record=heldout-42.csv:1").body();
            assertTrue(first.contains("Next record") && !first.contains("Previous record"));
            assertTrue(first.contains("/?run=" + selected + "&amp;record=heldout-42.csv%3A1"));
            String last = get(base + "/?run=" + selected + "&record=heldout-42.csv:60").body();
            assertTrue(last.contains("Previous record") && !last.contains("Next record"));
            var report = ReplayReport.read(store, all, "heldout-42.csv", 60);
            assertEquals(57, report.p95());
            var cursor = store.recent(all, 25, null).next();
            var third = store.recent(all, 25, cursor).next();
            assertEquals(cursor, store.newerCursor(all, 25, third));
            var page = get(base + "/?run=" + all + "&cursor=" + ResultsHttp.encodeCursor(third) + "&status=flagged");
            assertTrue(page.body().contains("status=flagged&amp;cursor=" + ResultsHttp.encodeCursor(cursor)));
            assertTrue(page.body().contains("Newer results"));
        } finally { server.stop(0); }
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

    @Test void dashboardDisplaysTheRunAndPagesThroughStoredPredictions() throws Exception {
        String run = "dashboard + test";
        for (int i = 1; i <= 26; i++) {
            var clock = Clock.fixed(Instant.ofEpochMilli(i), ZoneOffset.UTC);
            new PredictionStore(db, TABLE, clock).save(run, "flow:" + i, "forest<v1>", i == 25 ? "Generic" : "Normal");
        }
        var server = ResultsHttp.start(store, 0);
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var live = get(base + "/?run=dashboard+%2B+test&live=1");
            assertEquals(200, live.statusCode());
            String html = live.body();
            assertTrue(html.contains("http-equiv=\"refresh\""));
            assertTrue(html.contains("Records on this page</dt><dd>25</dd>"));
            assertTrue(html.contains("Flagged on this page</dt><dd>1</dd>"));
            assertTrue(html.contains("Normal on this page</dt><dd>24</dd>"));
            assertTrue(html.contains("flow:26") && html.contains("Generic") && html.contains("forest&lt;v1&gt;"));
            assertTrue(html.contains("1970-01-01 00:00:00.025") && html.contains("1970-01-01 00:00:00.026"));
            assertTrue(html.contains("Generic <strong>1</strong>"));
            assertTrue(html.contains("Most recent flag on this page · <strong>Generic</strong>"));
            assertTrue(html.contains("class=\"button live-on\""));
            String runUrl = "/?run=dashboard+%2B+test";
            assertTrue(html.contains("href=\"" + runUrl + "&amp;status=flagged&amp;live=1\""));
            var filtered = get(base + runUrl + "&status=flagged&live=1");
            assertEquals(200, filtered.statusCode());
            assertTrue(filtered.body().contains("aria-current=\"page\">Flagged</a>"));
            assertTrue(filtered.body().contains("aria-label=\"Details for flow:25\""));
            assertFalse(filtered.body().contains("aria-label=\"Details for flow:26\""));
            assertTrue(filtered.body().contains("http-equiv=\"refresh\""));
            var normal = get(base + runUrl + "&status=unflagged");
            assertTrue(normal.body().contains("aria-label=\"Details for flow:26\""));
            assertFalse(normal.body().contains("aria-label=\"Details for flow:25\""));
            assertEquals(400, get(base + runUrl + "&status=other").statusCode());
            var olderFlagged = java.util.regex.Pattern.compile("href=\"([^\"]+)\"[^>]*>Older results").matcher(filtered.body());
            assertTrue(olderFlagged.find());
            var noMatch = get(base + olderFlagged.group(1).replace("&amp;", "&"));
            assertTrue(noMatch.body().contains("No flagged predictions on this page."));
            assertTrue(noMatch.body().contains("href=\"" + runUrl + "&amp;status=flagged\">Back to latest"));
            assertTrue(html.contains("Pause live updates"));
            var home = get(base + "/");
            assertEquals(200, home.statusCode());
            var nextBatch = java.util.regex.Pattern.compile("href=\"([^\"]+)\"[^>]*>Browse next batch");
            for (int i = 0; !home.body().contains("href=\"/?run=dashboard+%2B+test\""); i++) {
                var batch = nextBatch.matcher(home.body());
                assertTrue(i < 5 && batch.find(), "Stored run missing from the browser");
                home = get(base + batch.group(1).replace("&amp;", "&"));
                assertEquals(200, home.statusCode());
            }
            var selected = get(base + "/?run=dashboard+%2B+test");
            assertTrue(selected.body().indexOf("name=\"record\"") > 0);
            assertTrue(selected.body().indexOf("name=\"record\"") < selected.body().indexOf("Traffic replay"));
            assertFalse(selected.body().contains("class=\"button live-on\""));
            var oldRecord = get(base + runUrl + "&record=flow%3A1");
            assertEquals(200, oldRecord.statusCode());
            assertTrue(oldRecord.body().contains("<dd>flow:1</dd>") && oldRecord.body().contains("forest&lt;v1&gt;"));
            assertEquals(404, get(base + "/?run=missing-run&record=flow%3A1").statusCode());
            assertEquals(200, get(base + runUrl + "&record=").statusCode());
            assertTrue(html.contains("href=\"" + runUrl + "&amp;live=1&amp;record=flow%3A25\""));
            assertTrue(html.indexOf("Most recent flag on this page") < html.indexOf("Latest predictions"));
            store.save("another-run", "only-in-another-run", "test-model", "DoS");
            assertFalse(get(base + "/?run=dashboard+%2B+test&live=1").body().contains("only-in-another-run"));
            var older = java.util.regex.Pattern.compile("href=\"([^\"]+)\"[^>]*>Older results").matcher(html);
            assertTrue(older.find());
            var next = get(base + older.group(1).replace("&amp;", "&"));
            assertEquals(200, next.statusCode());
            var details = java.util.regex.Pattern.compile("class=\"button record-link\" href=\"([^\"]+)\" aria-label=\"Details for flow:1\"").matcher(next.body());
            assertTrue(details.find());
            assertTrue(next.body().contains("<a href=\"" + details.group(1) + "\">flow:1</a>"));
            var opened = get(base + details.group(1).replace("&amp;", "&"));
            assertEquals(200, opened.statusCode());
            assertTrue(opened.body().contains("<dd>flow:1</dd>"));
            assertTrue(opened.body().contains("<dd>1970-01-01 00:00:00.001</dd>"));
            assertTrue(opened.body().contains("href=\"" + older.group(1) + "\">← Back to predictions"));
            assertFalse(next.body().contains("Most recent flag on this page"));
            assertFalse(next.body().contains("http-equiv=\"refresh\""));
            var empty = get(base + "/?run=unused-dashboard-run");
            assertEquals(200, empty.statusCode());
            assertTrue(empty.body().contains("No predictions stored"));
            assertFalse(empty.body().contains("Most recent flag on this page"));
        } finally {
            server.stop(0);
        }
    }

    @Test void checksReplayIdsAcrossPagesAndDetectsSubstitutedRows() {
        String run = "reconcile";
        for (int n = 1; n <= 101; n++) store.save(run, "traffic.csv:" + n, "forest", "Normal");
        assertTrue(ResultsApp.checkRun(store, run, "traffic.csv", 101));
        store.save(run, "traffic.csv:0102", "forest", "DoS");
        assertFalse(ResultsApp.checkRun(store, run, "traffic.csv", 102));
    }

    @Test void comparesMatchedWorkerTimingsAndKeepsUntimedOrMixedRunsOut() {
        var early = new PredictionStore(db, TABLE, Clock.fixed(Instant.ofEpochMilli(1100), ZoneOffset.UTC));
        var late = new PredictionStore(db, TABLE, Clock.fixed(Instant.ofEpochMilli(1300), ZoneOffset.UTC));
        early.save("baseline", "input.csv:1", "all-features", "Normal", 1000L);
        late.save("baseline", "input.csv:2", "all-features", "DoS", 1100L);
        late.save("baseline", "input.csv:1", "all-features", "Normal", 1200L);
        early.save("selected", "input.csv:1", "selected-features", "Normal", 1080L);
        late.save("selected", "input.csv:2", "selected-features", "Normal", 1260L);
        var baseline = ReplayReport.read(store, "baseline", "input.csv", 2);
        var selected = ReplayReport.read(store, "selected", "input.csv", 2);
        assertEquals(150.0, baseline.latency().getAverage());
        assertEquals(300, baseline.windowMillis());
        assertEquals(30.0, selected.latency().getAverage());
        assertDoesNotThrow(() -> ReplayReport.compare(baseline, selected));
        assertThrows(IllegalArgumentException.class, () -> ReplayReport.compare(selected, selected));
        early.save("selected", "input.csv:3", "other", "Normal", 1000L);
        assertThrows(IllegalStateException.class, () -> ReplayReport.read(store, "selected", "input.csv", 3).printTiming());
        early.save("legacy", "input.csv:1", "other", "Normal");
        var legacy = ReplayReport.read(store, "legacy", "input.csv", 1);
        assertTrue(legacy.complete());
        assertThrows(IllegalStateException.class, legacy::printTiming);
    }

    @Test void comparesTheWholePairByIdAndLinksOnlyDifferences() throws Exception {
        String batch = "abcdef01-234-n101-r10";
        String all = "all-features-" + batch, selected = "selected-features-" + batch;
        var server = ResultsHttp.start(store, 0);
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String comparison = "/?compare=" + batch;
            for (int i = 1; i <= 101; i++) {
                var timed = new PredictionStore(db, TABLE, Clock.fixed(Instant.ofEpochMilli(2000 + i), ZoneOffset.UTC));
                timed.save(all, "UNSW-NB15_4.csv:" + i, "all-features", i == 1 ? "Exploits" : "Normal", 1980L + i);
                if (i > 1) timed.save(selected, "UNSW-NB15_4.csv:" + i, "selected-features", "Normal", 1990L + i);
            }
            String run = get(base + "/?run=" + selected).body();
            assertTrue(run.contains("href=\"" + comparison + "\">Compare models"));
            String partial = get(base + comparison).body();
            assertTrue(partial.contains("100 of 101 matched"));
            assertFalse(partial.contains("Mean latency"));
            var last = new PredictionStore(db, TABLE, Clock.fixed(Instant.ofEpochMilli(2102), ZoneOffset.UTC));
            last.save(selected, "UNSW-NB15_4.csv:1", "selected-features", "Recon<script>", 2092L);
            String html = get(base + comparison).body();
            assertTrue(html.contains("20.00 ms") && html.contains("10.00 ms"));
            assertTrue(html.contains("841.67 records/s"));
            assertTrue(html.contains("Same class on 100 of 101 records"));
            assertTrue(html.contains("Recon&lt;script&gt;") && !html.contains("<script>"));
            assertTrue(html.contains("/?run=" + all + "&amp;record=UNSW-NB15_4.csv:1"));
            assertFalse(html.contains("UNSW-NB15_4.csv:2"));
            assertEquals(400, get(base + comparison + "&count=2").statusCode());
            assertEquals(400, get(base + comparison + "&live=1").statusCode());
            assertEquals(400, get(base + "/?compare=abcdef01-234-n1001-r1").statusCode());
            assertEquals(400, get(base + "/?compare=abcdef01-234-n2-r51").statusCode());
            assertEquals(400, get(base + "/?compare=bad&count=10").statusCode());
            assertEquals(400, get(base + "/?count=2&run=" + all).statusCode());
        } finally { server.stop(0); }
    }

    @Test void olderPairsNeedAnExplicitCountAndNeverInventTimings() throws Exception {
        String batch = "00000001-abc";
        String all = "all-features-" + batch, selected = "selected-features-" + batch;
        store.save(all, "UNSW-NB15_4.csv:1", "all-features", "Normal");
        assertEquals("", ReplayComparison.control(all, store, true));
        store.save(selected, "UNSW-NB15_4.csv:1", "selected-features", "Normal");
        assertTrue(ReplayComparison.control(all, store, true).contains("Original records per run"));
        assertThrows(IllegalArgumentException.class, () -> ReplayComparison.parse(batch, null));
        var pair = ReplayComparison.parse(batch, "1");
        String html = pair.render(store);
        assertTrue(html.contains("Timing is unavailable"));
        assertTrue(html.contains("Same class on 1 of 1"));
        assertFalse(html.contains("Mean latency"));
        store.save(all, "UNSW-NB15_4.csv:2", "selected-features", "Normal");
        store.save(selected, "UNSW-NB15_4.csv:2", "selected-features", "Normal");
        assertTrue(pair.render(store).contains("Comparison unavailable"));
        assertTrue(ReplayComparison.parse(batch, "2").render(store).contains("Comparison unavailable"));
    }

    @Test void heldOutPairsNeverUseRowsFromTheOriginalDemo() {
        var batch = "h42-01234567-abc-n1-r5";
        var all = "all-features-" + batch;
        var selected = "selected-features-" + batch;
        var pair = ReplayComparison.parse(batch, null);
        assertThrows(IllegalArgumentException.class, () -> ReplayComparison.parse("h42-01234567-abc", "1"));
        assertTrue(ReplayComparison.control(all, store, false).contains("?compare=" + batch));
        store.save(all, "heldout-42.csv:1", "all-features", "Normal");
        store.save(selected, "heldout-42.csv:1", "selected-features", "Generic");
        String page = pair.render(store);
        assertTrue(page.contains("Held-out sample") && page.contains("heldout-42.csv:1"));
        assertFalse(page.contains("may include training"));
        store.save(selected, "UNSW-NB15_4.csv:1", "selected-features", "Generic");
        assertTrue(pair.render(store).contains("Comparison unavailable"));
    }

    private static HttpResponse<String> get(String url) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
