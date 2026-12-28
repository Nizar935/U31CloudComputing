package ids.replay;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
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
            }, pool, Instant.now().plusSeconds(300));
            var request = new ReplayServer.Request(server.state().token(), "both", 10, 2);
            assertEquals(202, server.start(request));
            assertEquals(409, server.start(request));
            pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals("accepted", server.state().phase());
            assertEquals(List.of("all-features", "selected-features"),
                    server.state().runs().stream().map(ReplayServer.Run::version).toList());
            assertEquals(2, ids.stream().distinct().count());
            assertTrue(ids.get(0).endsWith("-n10-r2"));
            assertEquals(ids.get(0).replace("all-features-", "selected-features-"), ids.get(1));
            assertTrue(server.state().runs().stream().allMatch(run -> run.accepted() == 10));
        } finally { pool.shutdownNow(); }
    }

    @Test void limitsAndShortReadsDoNotReportSuccess() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try {
            var server = new ReplayServer((req, run, progress) -> progress.accept(1), pool, Instant.now().plusSeconds(60));
            String key = server.state().token();
            assertEquals(400, server.start(new ReplayServer.Request(key, "both", 1001, 10)));
            assertEquals(400, server.start(new ReplayServer.Request(key, "both", 5, 51)));
            assertEquals(422, server.start(new ReplayServer.Request(key, "both", 40, 1)));
            assertThrows(IllegalArgumentException.class, () -> server.start(new ReplayServer.Request(key, "unknown", 2, 1)));
            assertEquals(202, server.start(new ReplayServer.Request(key, "selected-features", 2, 1)));
            pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals("incomplete", server.state().phase());
        } finally { pool.shutdownNow(); }
    }
}
