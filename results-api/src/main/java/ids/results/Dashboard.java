package ids.results;

import com.sun.net.httpserver.HttpExchange;
import software.amazon.awssdk.core.exception.SdkException;

import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

final class Dashboard {
    private static final int PAGE_SIZE = 25;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withZone(ZoneOffset.UTC);
    private static final String RUN_FORM = """
            <form class="run-search" action="/" method="get" role="search"><label for="run">Find a run by ID</label><div class="input-row">
            <input id="run" name="run" type="search" placeholder="Enter run ID" required>
            <button type="submit">Open run</button></div></form>
            """;

    static void handle(HttpExchange exchange, PredictionStore store) throws IOException {
        if (!exchange.getRequestMethod().equals("GET")) {
            exchange.getResponseHeaders().set("Allow", "GET");
            page(exchange, 405, false, notice("Use GET to open the dashboard.", "/"));
            return;
        }
        if (exchange.getRequestURI().getRawPath().equals("/dashboard.css")) {
            try (var css = Dashboard.class.getResourceAsStream("/dashboard.css")) {
                if (css == null) throw new IOException("Missing dashboard stylesheet");
                send(exchange, 200, "text/css; charset=utf-8", css.readAllBytes());
            }
            return;
        }
        String retry = "/";
        try {
            var args = parameters(exchange.getRequestURI().getRawQuery());
            String run = args.get("run");
            if (run == null && (args.isEmpty() || args.keySet().equals(Set.of("afterRun", "afterRecord")))) {
                var after = args.isEmpty() ? null : new PredictionStore.RunKey(args.get("afterRun"), args.get("afterRecord"));
                page(exchange, 200, false, browse(store.browseRuns(after), after != null));
                return;
            }
            if (args.containsKey("afterRun") || args.containsKey("afterRecord")) throw new IllegalArgumentException("Invalid run listing address.");
            if (run == null || run.isBlank()) throw new IllegalArgumentException("Enter a run ID.");
            String latest = "/?run=" + encode(run);
            boolean live = "1".equals(args.get("live"));
            String cursor = args.get("cursor");
            if (args.containsKey("live") && (!live || cursor != null)) {
                throw new IllegalArgumentException("Auto-refresh is available on the latest page.");
            }
            if (cursor != null && cursor.isBlank()) throw new IllegalArgumentException("Invalid results cursor.");
            retry = latest + (live ? "&live=1" : cursor == null ? "" : "&cursor=" + encode(cursor));
            var results = store.recent(run, PAGE_SIZE, ResultsHttp.parseCursor(cursor));
            page(exchange, 200, live, view(run, latest, retry, results, live, cursor != null));
        } catch (IllegalArgumentException e) {
            page(exchange, 400, false, notice(e.getMessage(), "/"));
        } catch (SdkException e) {
            System.err.println("Dashboard lookup failed: " + e.getClass().getSimpleName());
            page(exchange, 503, false, RUN_FORM + notice("Couldn’t read the results store.", retry));
        }
    }

    private static String browse(PredictionStore.RunPage page, boolean continued) {
        StringBuilder html = new StringBuilder(RUN_FORM).append("<section class=\"panel lookup\"><h2>Stored runs</h2>");
        if (page.runs().isEmpty()) {
            html.append("<p>").append(continued ? "End of the run list." : "No runs stored yet. Runs appear after their first prediction is saved.").append("</p>");
        } else {
            html.append("<div class=\"run-list\">");
            for (String id : page.runs()) html.append(link("/?run=" + encode(id), escape(id)));
            html.append("</div>");
        }
        if (page.next() != null) {
            html.append("<p>Showing runs found in this batch of records.</p>").append(link("/?afterRun=" + encode(page.next().run())
                    + "&afterRecord=" + encode(page.next().record()), "Browse next batch"));
        }
        if (continued) html.append(link("/", "Back to first batch"));
        return html.append("</section>").toString();
    }

    private static String view(String run, String latest, String current, PredictionStore.Page page,
                               boolean live, boolean older) throws IOException {
        var rows = page.results();
        long flagged = rows.stream().filter(PredictionStore.Result::alert).count();
        String refreshTime = TIME.format(Instant.now());
        StringBuilder html = new StringBuilder();
        if (!live) html.append(RUN_FORM);
        html.append("<section class=\"run-heading\"><div><span class=\"label\">Replay run</span><h2>")
                .append(escape(run)).append("</h2></div>").append(link("/", "Browse runs")).append("</section>");
        html.append("<dl class=\"metrics\" aria-label=\"Counts on this page\">")
                .append(metric("Records on this page", rows.size(), ""))
                .append(metric("Flagged on this page", flagged, "flag"))
                .append(metric("Normal on this page", rows.size() - flagged, "normal")).append("</dl>");
        if (!rows.isEmpty()) {
            var classes = new TreeMap<String, Integer>();
            for (var row : rows) classes.merge(row.predictedClass(), 1, Integer::sum);
            html.append("<section class=\"panel breakdown\"><h2>Predicted classes on this page</h2><ul>");
            classes.forEach((name, count) -> html.append("<li>").append(escape(name)).append(" <strong>").append(count).append("</strong></li>"));
            html.append("</ul></section>");
        }
        html.append("<section class=\"panel\"><div class=\"table-head\"><div><h2>")
                .append(older ? "Earlier predictions" : "Latest predictions")
                .append("</h2><p>Updated ").append(refreshTime).append(" UTC</p></div><div class=\"actions\">")
                .append(link(current, "Refresh"));
        if (!older) html.append(link(live ? latest : latest + "&live=1", live ? "Pause live updates · 10s" : "Start live updates · 10s"));
        html.append("</div></div>");
        if (rows.isEmpty()) {
            html.append("<p class=\"empty\">").append(older ? "No more predictions on this page." :
                    "No predictions stored for this run yet. Check the run ID or refresh after the worker saves a result.")
                    .append("</p>");
        } else {
            html.append("""
                    <div class="table-scroll" tabindex="0" role="region" aria-label="Stored predictions">
                    <table><thead><tr><th>Record ID</th><th>Prediction</th><th>Status</th><th>Model version</th>
                    <th>Stored (UTC)</th></tr></thead><tbody>
                    """);
            for (var row : rows) {
                html.append("<tr><td class=\"id\">").append(escape(row.recordId())).append("</td><td>")
                        .append(escape(row.predictedClass())).append("</td><td>")
                        .append(row.alert() ? "<span class=\"pill alert\">Flagged</span>" : "<span class=\"pill ok\">Normal</span>")
                        .append("</td><td>").append(escape(row.modelVersion())).append("</td><td class=\"time\">")
                        .append(TIME.format(Instant.ofEpochMilli(row.storedAtMillis()))).append("</td></tr>");
            }
            html.append("</tbody></table></div>");
        }
        html.append("</section><nav aria-label=\"Results pages\" class=\"pages\">");
        if (older) html.append(link(latest, "Back to latest"));
        if (page.next() != null) html.append(link(latest + "&cursor=" + encode(ResultsHttp.encodeCursor(page.next())), "Older results"));
        return html.append("</nav>").toString();
    }

    private static String metric(String label, long count, String style) {
        return "<div class=\"" + style + "\"><dt>" + label + "</dt><dd>" + count + "</dd></div>";
    }

    private static String notice(String message, String retry) {
        return "<section class=\"panel notice\" role=\"alert\"><h2>Unable to show results</h2><p>" + escape(message)
                + "</p>" + link(retry, retry.equals("/") ? "Open a run" : "Try again") + "</section>";
    }

    private static String link(String href, String title) {
        return "<a class=\"button\" href=\"" + escape(href) + "\">" + title + "</a>";
    }

    private static String encode(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static Map<String, String> parameters(String query) {
        var args = new HashMap<String, String>();
        if (query == null || query.isEmpty()) return args;
        for (String part : query.split("&", -1)) {
            var pair = part.split("=", 2);
            if (pair.length != 2 || !Set.of("run", "cursor", "live", "afterRun", "afterRecord").contains(pair[0])
                    || args.putIfAbsent(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8)) != null) {
                throw new IllegalArgumentException("Invalid dashboard address.");
            }
        }
        return args;
    }

    private static void page(HttpExchange exchange, int status, boolean live, String content) throws IOException {
        String html = """
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                %s<title>Analyst dashboard · UG-31</title><link rel="stylesheet" href="/dashboard.css"></head>
                <body><header><div class="wrap brand"><span class="mark" aria-hidden="true"></span>
                <strong>UG-31</strong><span class="divider" aria-hidden="true"></span>Cloud IDS</div></header>
                <main class="wrap"><h1>Analyst dashboard</h1>%s</main></body></html>
                """.formatted(live ? "<meta http-equiv=\"refresh\" content=\"10\">" : "", content);
        exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'none'; style-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'");
        send(exchange, status, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int code, String type, byte[] data) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(code, data.length);
        exchange.getResponseBody().write(data);
    }
}
