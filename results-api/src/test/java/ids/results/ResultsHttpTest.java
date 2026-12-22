package ids.results;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

class ResultsHttpTest {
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
