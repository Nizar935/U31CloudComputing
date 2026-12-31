package ids.replay;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ReplayServerTest {
    @Test void pairedRunsUseDistinctIdsAndRejectDoubleSubmissions() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try {
            var ids = new ArrayList<String>();
            var server = new ReplayServer((request, run, progress) -> {
                ids.add(run.id());
                progress.accept(request.count());
            }, (run, count) -> {}, pool, Instant.now().plusSeconds(300));
            var request = new ReplayServer.Request(server.state().token(), "both", 10, 2);
            assertEquals(202, server.start(request));
            assertEquals(409, server.start(request));
            pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals("complete", server.state().phase());
            assertEquals(List.of("all-features", "selected-features"),
                    server.state().runs().stream().map(ReplayServer.Run::version).toList());
            assertEquals(2, ids.stream().distinct().count());
            assertTrue(ids.get(0).endsWith("-n10-r2"));
            assertEquals(ids.get(0).replace("all-features-", "selected-features-"), ids.get(1));
            assertTrue(server.state().runs().stream().allMatch(run -> run.accepted() == 10));
        } finally { pool.shutdownNow(); }
    }

    @Test void fullSplitNeedsEnoughTimeForBothModels() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        var stored = new ArrayList<Integer>();
        try {
            var server = new ReplayServer((req, run, progress) -> progress.accept(req.count()),
                    (run, count) -> stored.add(count), pool, Instant.now().plusSeconds(7200));
            String token = server.state().token();
            assertEquals(422, server.start(new ReplayServer.Request(token, "both", 128089, 20)));
            assertEquals(202, server.start(new ReplayServer.Request(token, "both", 128089, 50)));
            pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals("complete", server.state().phase());
            assertEquals(List.of(128089, 128089), stored);
            assertTrue(server.state().runs().stream().allMatch(run -> run.id().endsWith("-n128089-r50")));
        } finally { pool.shutdownNow(); }
    }

    @Test void limitsAndShortReadsDoNotReportSuccess() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try {
            var server = new ReplayServer((req, run, progress) -> progress.accept(1), (run, count) -> fail(),
                    pool, Instant.now().plusSeconds(60));
            String key = server.state().token();
            assertEquals(400, server.start(new ReplayServer.Request(key, "both", 128090, 10)));
            assertEquals(400, server.start(new ReplayServer.Request(key, "both", 5, 401)));
            assertEquals(400, server.start(new ReplayServer.Request(key, "both", 5, 0)));
            assertEquals(422, server.start(new ReplayServer.Request(key, "both", 40, 1)));
            assertThrows(IllegalArgumentException.class, () -> server.start(new ReplayServer.Request(key, "unknown", 2, 1)));
            assertEquals(202, server.start(new ReplayServer.Request(key, "selected-features", 2, 1)));
            pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals("incomplete", server.state().phase());
        } finally { pool.shutdownNow(); }
    }

    @Test void secondModelWaitsForStoredResultsAndBlocksOtherStarts() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        var waiting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var events = new ArrayList<String>();
        try {
            var server = new ReplayServer((request, run, progress) -> {
                events.add("sent " + run.version());
                progress.accept(request.count());
            }, (run, count) -> {
                waiting.countDown();
                release.await(5, TimeUnit.SECONDS);
                events.add("stored " + count);
            }, pool, Instant.now().plusSeconds(400));
            assertEquals(202, server.start(new ReplayServer.Request(server.state().token(), "both", 10000, 400)));
            assertTrue(server.state().runs().stream().allMatch(run -> run.id().endsWith("-n10000-r400")));
            assertTrue(waiting.await(3, TimeUnit.SECONDS));
            assertEquals("storing", server.state().phase());
            assertEquals(409, server.start(new ReplayServer.Request(server.state().token(), "both", 1, 1)));
            assertEquals(0, server.state().runs().get(1).accepted());
            release.countDown();
            pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals(List.of("sent all-features", "stored 10000", "sent selected-features", "stored 10000"), events);
            assertEquals("complete", server.state().phase());
        } finally { release.countDown(); pool.shutdownNow(); }
    }
}
