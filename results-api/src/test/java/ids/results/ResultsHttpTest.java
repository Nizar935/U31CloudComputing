package ids.results;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

class ResultsHttpTest {
    @Test void largeRunsAreOnlyValidForTheHeldOutSample() {
        String batch = "h42-12345678-abc";
        var pair = ReplayComparison.parse(batch + "-n10000-r100", null);
        assertEquals(10000, pair.count());
        assertEquals(100, pair.rate());
        assertEquals(128089, ReplayComparison.parse(batch + "-n128089-r100", null).count());
        assertThrows(IllegalArgumentException.class, () -> ReplayComparison.parse(batch + "-n128090-r100", null));
        assertEquals(101, ReplayComparison.parse(batch + "-n10000-r101", null).rate());
        assertEquals(400, ReplayComparison.parse(batch + "-n128089-r400", null).rate());
        assertThrows(IllegalArgumentException.class, () -> ReplayComparison.parse(batch + "-n10000-r401", null));
        assertThrows(IllegalArgumentException.class, () -> ReplayComparison.parse("12345678-abc-n1000-r51", null));
        assertThrows(IllegalArgumentException.class, () -> ReplayComparison.parse("12345678-abc-n10000-r100", null));
    }

    @Test void presetsAndRecordNavigation() {
        assertEquals(128089, Dashboard.singleRunSize("selected-features-h42-12345678-abc-single-n128089"));
        assertEquals(0, Dashboard.singleRunSize("all-features-h42-12345678-abc-n20-r10"));
        assertTrue(ReplayPanel.form("key", "setup=load").contains("value=\"100\""));
        assertTrue(ReplayPanel.form("key", "setup=compare").contains("value=\"50\""));
        assertTrue(ReplayPanel.form("key").contains("value=\"200\""));
        assertTrue(ReplayPanel.form("key").contains("name=\"rate\" min=\"1\" max=\"400\" value=\"20\""));
    }

    @Test void liveProgressDoesNotShowAnOutdatedCountOrHideIncompleteDelivery() {
        assertEquals("Sending 375 records", ReplayPanel.senderProgress(true, 180, 182, 375));
        assertEquals("200 / 375 accepted", ReplayPanel.senderProgress(true, 200, 182, 375));
        assertEquals("374 / 375 accepted", ReplayPanel.senderProgress(false, 374, 375, 375));
    }

    @Test void replayFormAcceptsOnlyItsFourFields() {
        String form = "token=abc&model=both&count=20&rate=5";
        assertEquals(20, ReplayPanel.parse(form).get("count"));
        assertThrows(IllegalArgumentException.class, () -> ReplayPanel.parse(form + "&rate=20"));
        assertThrows(IllegalArgumentException.class, () -> ReplayPanel.parse(form + "&endpoint=other"));
        assertTrue(ReplayPanel.form("abc").contains("value=\"both\""));
    }
    @Test void reportsStoreOutageAndKeepsServiceHealthIndependent() throws Exception {
        try (var db = ResultsApp.localClient("http://127.0.0.1:1")) {
            var server = ResultsHttp.start(new PredictionStore(db, "unused"), 0);
            try {
                String base = "http://127.0.0.1:" + server.getAddress().getPort();
                var client = HttpClient.newHttpClient();
                var home = client.send(HttpRequest.newBuilder(URI.create(base)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(503, home.statusCode());
                assertTrue(home.body().contains("Record ID (optional)"));
                var health = client.send(HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, health.statusCode());
                assertEquals("up", ResultsHttp.JSON.readTree(health.body()).get("status").asText());
                var css = client.send(HttpRequest.newBuilder(URI.create(base + "/dashboard.css")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, css.statusCode());
                assertTrue(css.headers().firstValue("Content-Type").orElseThrow().startsWith("text/css"));
                var failed = client.send(HttpRequest.newBuilder(URI.create(base + "/?run=offline")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(503, failed.statusCode());
                assertTrue(failed.body().contains("Unable to show results"));
                assertFalse(failed.body().contains("No predictions stored"));
            } finally {
                server.stop(0);
            }
        }
    }

    @Test void invalidRequestsDoNotRequireDatabaseAccess() throws Exception {
        try (var db = ResultsApp.localClient("http://127.0.0.1:1")) {
            var server = ResultsHttp.start(new PredictionStore(db, "unused"), 0);
            try {
                String base = "http://127.0.0.1:" + server.getAddress().getPort();
                var client = HttpClient.newHttpClient();
                for (String query : new String[]{"?cursor=bad!", "?limit=101", "?limit=0", "?limit=1&limit=2", "?limit=abc"}) {
                    var req = HttpRequest.newBuilder(URI.create(base + "/runs/demo/results" + query)).GET().build();
                    assertEquals(400, client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode(), query);
                }
                var post = HttpRequest.newBuilder(URI.create(base + "/runs/demo/results"))
                        .POST(HttpRequest.BodyPublishers.noBody()).build();
                var reply = client.send(post, HttpResponse.BodyHandlers.discarding());
                assertEquals(405, reply.statusCode());
                assertEquals("GET", reply.headers().firstValue("Allow").orElseThrow());
                var unknown = HttpRequest.newBuilder(URI.create(base + "/records")).GET().build();
                assertEquals(404, client.send(unknown, HttpResponse.BodyHandlers.discarding()).statusCode());
            } finally {
                server.stop(0);
            }
        }
    }
}
