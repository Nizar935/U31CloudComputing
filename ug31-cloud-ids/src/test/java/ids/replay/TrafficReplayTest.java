package ids.replay;

import com.sun.net.httpserver.HttpServer;
import ids.cloud.RecordMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TrafficReplayTest {
    @TempDir Path directory;

    @Test void dashboardRejectsTrafficWithAnswersAttached() throws Exception {
        Path input = directory.resolve("heldout-42.csv");
        Files.writeString(input, "1,".repeat(47) + "Generic,1\n");
        assertThrows(IllegalArgumentException.class, () -> TrafficReplay.replay(
                new String[]{input.toString(), "label-check", "1", "20", "http://127.0.0.1/records"},
                (uri, body) -> fail("Labelled input reached the request builder"),
                "all-features", n -> fail("Unexpected receipt")));
    }

    @Test void countsOutOfOrderReceiptsOnceAndLimitsOutstandingRequests() throws Exception {
        exercise(202);
    }

    @Test void rejectionStopsTheRunBeforeAllRowsAreSubmitted() throws Exception {
        exercise(403);
    }

    private void exercise(int status) throws Exception {
        Path input = directory.resolve("heldout-42.csv");
        Files.write(input, Collections.nCopies(60, "1,".repeat(46) + "1"));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var pool = Executors.newFixedThreadPool(15);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var accepted = new AtomicInteger();
        var completed = new CountDownLatch(1);
        var ids = ConcurrentHashMap.<String>newKeySet();
        server.setExecutor(pool);
        server.createContext("/records", exchange -> {
            int simultaneous = active.incrementAndGet();
            peak.accumulateAndGet(simultaneous, Math::max);
            try (exchange) {
                var msg = RecordMessage.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (!ids.add(msg.recordId()) || !msg.modelVersion().equals("selected-features")
                        || msg.features().size() != 47 || msg.features().containsKey("Label")) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                if (msg.recordId().endsWith(":1")) {
                    if (!completed.await(4, TimeUnit.SECONDS)) {
                        exchange.sendResponseHeaders(500, -1);
                        return;
                    }
                } else {
                    Thread.sleep(25);
                }
                exchange.sendResponseHeaders(status, -1);
                completed.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally { active.decrementAndGet(); }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/records";
            int result = TrafficReplay.replay(new String[]{input.toString(), "test", "60", "1000", endpoint},
                    (uri, body) -> HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8))
                            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    "selected-features", n -> assertEquals(accepted.incrementAndGet(), n));
            assertEquals(status == 202 ? 0 : 1, result);
            assertTrue(peak.get() >= 2 && peak.get() <= 6);
            assertEquals(status == 202 ? 60 : 0, accepted.get());
            if (status == 202) assertEquals(60, ids.size());
            else assertTrue(ids.size() < 60);
        } finally { server.stop(0); pool.shutdownNow(); }
    }

    @Test void retriesTemporaryFailuresWithTheSameIdsAndStopsAfterThreeAttempts() throws Exception {
        Path input = directory.resolve("heldout-42.csv");
        Files.writeString(input, "1,".repeat(46) + "1\n");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var bodies = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server.createContext("/records", exchange -> {
            try (exchange) {
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(bodies.size() == 2 ? 202 : 503, -1);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/records";
            var accepted = new AtomicInteger();
            for (int i = 0; i < 2; i++) {
                assertEquals(i, TrafficReplay.replay(new String[]{input.toString(), "test-" + i, "1", "20", url},
                        (uri, body) -> HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                        "all-features", n -> accepted.incrementAndGet()));
            }
            assertEquals(1, accepted.get());
            assertEquals(5, bodies.size());
            assertEquals(bodies.get(0), bodies.get(1));
            assertEquals(1, bodies.subList(2, 5).stream().distinct().count());
        } finally { server.stop(0); }
    }
}
