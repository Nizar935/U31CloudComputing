package ids.results;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ids.results.Dashboard.escape;

final class ReplayPanel {
    private static final URI SENDER = URI.create("http://127.0.0.1:8082/replay");
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    record Run(String id, String version, int accepted) {}
    record State(String token, String phase, int count, int rate, List<Run> runs) {}

    static boolean enabled() { return "true".equals(System.getenv("REPLAY_ENABLED")); }

    record Score(double accuracy, double precision, double recall, double f1, Double macroFar) {}
    record Report(Score baseline, Score selected, List<String> actual, List<String> missing) {}

    static Report scores(String[] baseline, String[] selected) {
        if (!enabled()) return null;
        try {
            var input = ResultsHttp.JSON.writeValueAsBytes(Map.of("baseline", baseline, "selected", selected));
            var request = HttpRequest.newBuilder(SENDER.resolve("/scores")).timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(input)).build();
            var response = CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) return null;
            var report = ResultsHttp.JSON.readValue(response.body(), Report.class);
            return report.actual().size() == baseline.length ? report : null;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return null;
        }
    }

    static void handle(HttpExchange exchange, PredictionStore store) throws IOException {
        boolean post = "POST".equals(exchange.getRequestMethod());
        if (!post && !"GET".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            return;
        }
        var request = HttpRequest.newBuilder(SENDER).timeout(Duration.ofSeconds(3));
        if (post) {
            String type = exchange.getRequestHeaders().getFirst("Content-Type");
            if (type == null || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/x-www-form-urlencoded")) {
                exchange.sendResponseHeaders(415, -1);
                return;
            }
            var body = exchange.getRequestBody().readNBytes(513);
            if (body.length > 512) { exchange.sendResponseHeaders(413, -1); return; }
            request.POST(HttpRequest.BodyPublishers.ofByteArray(ResultsHttp.JSON.writeValueAsBytes(
                    parse(new String(body, StandardCharsets.UTF_8)))));
        }
        HttpResponse<byte[]> response;
        try {
            response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            Dashboard.page(exchange, 503, false, message("Sender unavailable. Check the replay status before trying again."));
            return;
        }
        if (post && response.statusCode() == 202) {
            exchange.getResponseHeaders().set("Location", "/replay");
            exchange.sendResponseHeaders(303, -1);
            return;
        }
        if (response.statusCode() != 200) {
            String detail = switch (response.statusCode()) {
                case 409 -> "Another replay started or this form has expired.";
                case 422 -> "There isn't enough time left in this session. Try fewer records or a higher rate.";
                default -> "Check the model, record count and rate.";
            };
            Dashboard.page(exchange, response.statusCode(), false, message(detail));
            return;
        }
        var state = ResultsHttp.JSON.readValue(response.body(), State.class);
        boolean sending = "sending".equals(state.phase());
        boolean busy = sending || "storing".equals(state.phase());
        StringBuilder html = new StringBuilder();
        if (!state.runs().isEmpty()) {
            html.append("<section class=\"panel replay-panel\"><div class=\"run-heading\"><h2>")
                .append(switch (state.phase()) {
                    case "sending" -> "Sending records";
                    case "storing" -> "Waiting for predictions";
                    case "complete" -> "Replay complete";
                    default -> "Replay incomplete";
                })
                .append("</h2><a class=\"button\" href=\"/replay\">Refresh</a></div>")
                .append("<p>Target rate ").append(state.rate()).append(" records/s per run. ")
                .append("The next run waits for all predictions from the current run.</p>");
            for (var run : state.runs()) {
                if (state.count() > 10_000) {
                    boolean stored = "complete".equals(state.phase()) ||
                            (busy && state.runs().size() == 2 && run == state.runs().get(0) && state.runs().get(1).accepted() > 0);
                    html.append("<article class=\"replay-run\"><strong>").append(escape(run.version()))
                        .append("</strong><span>").append(run.accepted()).append(" / ").append(state.count())
                        .append(" accepted</span><span>").append(stored ? "All stored" : "Storage pending verification")
                        .append("</span>").append(Dashboard.link("/?run=" + run.id(), "View predictions →")).append("</article>");
                    continue;
                }
                var report = ReplayReport.read(store, run.id(), "heldout-42.csv", state.count());
                html.append("<article class=\"replay-run\"><div><strong>")
                    .append("all-features".equals(run.version()) ? "All features" : "GOA-GA selected features")
                    .append("</strong><p>").append(escape(run.id())).append("</p></div>")
                    .append("<span>").append(senderProgress(sending, run.accepted(), report.matched(), state.count())).append("</span>")
                    .append("<span>").append(report.matched()).append(" stored</span>")
                    .append("<span class=\"pill alert\">").append(report.flagged()).append(" flagged</span>")
                    .append("<a class=\"button\" href=\"/?run=").append(escape(run.id()))
                    .append(report.complete() ? "" : "&amp;live=1").append("\">View predictions →</a></article>");
            }
            if (state.runs().size() == 2 && !busy) {
                html.append(ReplayComparison.control(state.runs().get(0).id(), store, false));
            }
            html.append("</section>");
        }
        if (!busy) html.append(form(state.token(), exchange.getRequestURI().getRawQuery()));
        Dashboard.page(exchange, 200, busy, html.toString());
    }

    static String senderProgress(boolean sending, int accepted, int stored, int count) {
        // Predictions can arrive between reading the sender and reading DynamoDB.
        if (sending && stored > accepted) return "Sending " + count + " records";
        return accepted + " / " + count + " accepted";
    }

    static Map<String, Object> parse(String body) {
        var params = new HashMap<String, String>();
        for (String field : body.split("&", -1)) {
            var pair = field.split("=", 2);
            if (pair.length != 2 || params.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8)) != null)
                throw new IllegalArgumentException();
        }
        if (!params.keySet().equals(Set.of("token", "model", "count", "rate"))) throw new IllegalArgumentException();
        return Map.of("token", params.get("token"), "model", params.get("model"),
                "count", Integer.parseInt(params.get("count")), "rate", Integer.parseInt(params.get("rate")));
    }

    private static String message(String text) {
        return "<section class=\"panel replay-panel\"><p>" + text + "</p><a href=\"/replay\">Check replay status</a></section>";
    }

    static final int MAX_RATE = 400;

    static String form(String token) { return form(token, null); }

    static String form(String token, String preset) {
        int count = "setup=compare".equals(preset) || "setup=load".equals(preset) ? 10000 : 200;
        int rate = "setup=load".equals(preset) ? 100 : count == 10000 ? 50 : 20;
        return """
                <section class="panel replay-panel">
                <div class="label">UNSW-NB15 · Held-out test data · Seed 42</div><h2>Start a traffic replay</h2>
                <p>Choose a starting point, then adjust the settings. Both models receive the same rows in the same order.</p>
                <nav class="actions" aria-label="Replay presets">
                <a class="button" href="/replay?setup=demo">Quick demo · 200 at 20/s</a>
                <a class="button" href="/replay?setup=compare">Compare · 10,000 at 50/s</a>
                <a class="button" href="/replay?setup=load">Load test · 10,000 at 100/s</a></nav>
                <form method="post" action="/replay" class="replay-controls">
                <input type="hidden" name="token" value="%s">
                <label>Detection model<select name="model">
                <option value="selected-features">GOA-GA selected features</option>
                <option value="all-features">All features</option>
                <option value="both" selected>Both models, one after the other</option></select></label>
                <label>Records per run<input type="number" name="count" min="1" max="128089" value="%d" required></label>
                <label>Target records per second<input type="number" name="rate" min="1" max="%d" value="%d" required></label>
                <button type="submit">Start replay</button></form>
                <p class="replay-note">The rate sets how quickly traffic arrives. Compare observed throughput and latency once both runs finish.</p>
                <p class="replay-note">1–128,089 records per model · 1–%d records/s. At 400/s, sending both full runs takes at least 10 minutes 41 seconds. Allow extra time for the queue to drain.</p>
                </section>
                """.formatted(escape(token), count, MAX_RATE, rate, MAX_RATE);
    }
}
