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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

final class Dashboard {
    private static final int PAGE_SIZE = 25;
    private static final List<String> STATUSES = List.of("all", "flagged", "unflagged");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter SAVED_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS")
            .withZone(ZoneOffset.UTC);
    private static String lookup(String run, String record) {
        return """
                <form id="lookup" class="id-lookup" action="/" method="get" role="search">
                <label>Run ID<input name="run" value="%s" required></label>
                <label>Record ID (optional)<input name="record" value="%s"></label>
                <button type="submit">Look up</button></form>
                """.formatted(escape(run), escape(record));
    }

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
            if (args.containsKey("pairs")) {
                if (!"1".equals(args.get("pairs")) || !(args.size() == 1 ||
                        args.keySet().equals(Set.of("pairs", "afterRun", "afterRecord")))) {
                    throw new IllegalArgumentException("Invalid comparison list address.");
                }
                retry = "/?pairs=1";
                var key = args.size() == 1 ? null : new PredictionStore.RunKey(args.get("afterRun"), args.get("afterRecord"));
                page(exchange, 200, false, savedPairs(store.savedPairs(key), key != null));
                return;
            }
            if (args.containsKey("compare")) {
                if (!Set.of("compare", "count").containsAll(args.keySet())) {
                    throw new IllegalArgumentException("Invalid comparison address.");
                }
                var pair = ReplayComparison.parse(args.get("compare"), args.get("count"));
                retry = pair.url();
                page(exchange, 200, false, pair.render(store));
                return;
            }
            if (args.containsKey("count")) throw new IllegalArgumentException("Choose a pair of replays first.");
            String run = args.get("run");
            if (run == null && (args.isEmpty() || args.keySet().equals(Set.of("afterRun", "afterRecord")))) {
                var after = args.isEmpty() ? null : new PredictionStore.RunKey(args.get("afterRun"), args.get("afterRecord"));
                page(exchange, 200, false, browse(store.browseRuns(after), after != null));
                return;
            }
            if (args.containsKey("afterRun") || args.containsKey("afterRecord")) throw new IllegalArgumentException("Invalid run listing address.");
            if (run == null || run.isBlank()) throw new IllegalArgumentException("Enter a run ID.");
            String latest = "/?run=" + encode(run);
            var pair = ReplayComparison.fromRun(run);
            String record = args.getOrDefault("record", "");
            boolean live = "1".equals(args.get("live"));
            String cursor = args.get("cursor");
            if (args.containsKey("live") && (!live || cursor != null)) {
                throw new IllegalArgumentException("Auto-refresh is available on the latest page.");
            }
            if (cursor != null && cursor.isBlank()) throw new IllegalArgumentException("Invalid results cursor.");
            String status = args.getOrDefault("status", "all");
            if (!STATUSES.contains(status)) throw new IllegalArgumentException("Unknown prediction status.");
            String position = live ? "&live=1" : cursor == null ? "" : "&cursor=" + encode(cursor);
            retry = filterUrl(latest, status) + position;
            var after = ResultsHttp.parseCursor(cursor);
            if (!record.isEmpty()) {
                String back = link(retry, "← Back to predictions");
                retry = recordUrl(retry, record);
                var found = store.get(run, record);
                String controls = pair == null ? "" : pair.otherModel(run, record) + link(pair.url(), "Compare models");
                String body = "<nav class=\"actions compare-nav\">" + back + controls + "</nav>"
                        + lookup(run, record) + found.map(Dashboard::recordDetails).orElse(
                        "<p class=\"panel empty\">No stored prediction for this record ID in this replay.</p>");
                int total = pair == null ? singleRunSize(run) : pair.count();
                if (total > 0 && record.matches("heldout-42\\.csv:[1-9][0-9]{0,5}")) {
                    int n = Integer.parseInt(record.substring(record.indexOf(':') + 1));
                    if (n <= total) {
                        body += "<nav class=\"pages\" aria-label=\"Test sample order\">"
                                + (n > 1 ? link(recordUrl(filterUrl(latest, status) + position, "heldout-42.csv:" + (n - 1)), "← Previous record") : "")
                                + "Row " + n + " of " + total
                                + (n < total ? link(recordUrl(filterUrl(latest, status) + position, "heldout-42.csv:" + (n + 1)), "Next record →") : "")
                                + "</nav>";
                    }
                }
                page(exchange, found.isPresent() ? 200 : 404, false, body);
                return;
            }
            var results = store.recent(run, PAGE_SIZE, after);
            String compare = ReplayComparison.control(run, store, !results.results().isEmpty() && !live);
            if (pair != null) compare = pair.otherModel(run, null) + compare;
            var newer = after == null ? null : store.newerCursor(run, PAGE_SIZE, after);
            page(exchange, 200, live, view(run, latest, position, results, live, cursor != null, status, compare, newer));
        } catch (IllegalArgumentException e) {
            page(exchange, 400, false, notice(e.getMessage(), "/"));
        } catch (SdkException e) {
            System.err.println("Dashboard lookup failed: " + e.getClass().getSimpleName());
            page(exchange, 503, false, lookup("", "") + notice("Couldn’t read the results store.", retry));
        }
    }

    static int singleRunSize(String run) {
        if (!run.matches("(?:all|selected)-features-h42-[0-9a-f]{8}-[0-9a-f]{3}-single-n[1-9][0-9]{0,5}")) return 0;
        int count = Integer.parseInt(run.substring(run.lastIndexOf("-n") + 2));
        return count <= 128_089 ? count : 0;
    }

    private static String savedPairs(PredictionStore.SavedPairs page, boolean continued) {
        var html = new StringBuilder("<section class=\"panel lookup\"><h2>Saved comparisons</h2>"
                + "<p>Paired replays on held-out traffic, newest in this batch first. Both runs must finish to show scores.</p>");
        int before = html.length();
        page.saved().entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()).forEach(entry -> {
            var pair = ReplayComparison.fromRun(entry.getKey());
            if (pair == null) return;
            html.append("<article class=\"pair\"><div><strong>").append(pair.count()).append(" records per model · ")
                    .append(pair.rate()).append("/s target</strong><div class=\"label\">")
                    .append(TIME.format(Instant.ofEpochMilli(entry.getValue()))).append(" UTC · ")
                    .append(pair.batch()).append("</div></div><div class=\"actions\">")
                    .append(pair.modelLinks()).append("</div></article>");
        });
        if (html.length() == before) html.append("<p>No paired replays found in this batch.</p>");
        html.append("</section><nav class=\"pages\">");
        if (continued) html.append(link("/?pairs=1", "Back to first batch"));
        if (page.next() != null) html.append(link("/?pairs=1&afterRun=" + encode(page.next().run())
                + "&afterRecord=" + encode(page.next().record()), "More comparisons →"));
        return html.append("</nav>").toString();
    }

    private static String browse(PredictionStore.RunPage page, boolean continued) {
        StringBuilder html = new StringBuilder(lookup("", "")).append("<section class=\"panel lookup\"><h2>Traffic replays</h2>")
                .append("<p>A replay is one batch of traffic sent through the detector. Choose its name to see which records the model flagged.</p>");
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
        if (continued) html.append(link("/", "← Back to first batch"));
        return html.append("</section>").toString();
    }

    private static String recordUrl(String runUrl, String id) {
        return runUrl + "&record=" + encode(id);
    }

    private static String recordDetails(PredictionStore.Result row) {
        return """
                <section class="panel record-detail"><h2>Stored prediction</h2><dl>
                <dt>Record ID</dt><dd>%s</dd><dt>Run ID</dt><dd>%s</dd>
                <dt>Predicted class</dt><dd>%s</dd><dt>Status</dt><dd>%s</dd>
                <dt>Model version</dt><dd>%s</dd><dt>Saved (UTC)</dt><dd>%s</dd></dl></section>
                """.formatted(escape(row.recordId()), escape(row.runId()), escape(row.predictedClass()),
                        row.alert() ? "Flagged" : "Unflagged", escape(row.modelVersion()),
                        SAVED_TIME.format(Instant.ofEpochMilli(row.storedAtMillis())));
    }

    private static String view(String run, String runUrl, String position, PredictionStore.Page page,
                               boolean live, boolean older, String status, String compare, PredictionStore.Position newer) throws IOException {
        var rows = page.results();
        String latest = filterUrl(runUrl, status);
        String current = latest + position;
        long flagged = rows.stream().filter(PredictionStore.Result::alert).count();
        String refreshTime = TIME.format(Instant.now());
        StringBuilder html = new StringBuilder();
        html.append(live ? link(latest + "#lookup", "Pause to look up an ID") : lookup(run, ""));
        html.append("<section class=\"run-heading\"><div>")
                .append("<span class=\"label\">Traffic replay</span><h2>").append(escape(run)).append("</h2></div>")
                .append("<div class=\"actions\">").append(compare).append("</div></section>");
        html.append("<dl class=\"metrics\" aria-label=\"Counts on this page\">")
                .append(metric("Records on this page", rows.size(), ""))
                .append(metric("Flagged on this page", flagged, "flag"))
                .append(metric("Normal on this page", rows.size() - flagged, "normal")).append("</dl>");
        if (!rows.isEmpty()) {
            var classes = new TreeMap<String, Integer>();
            for (var row : rows) classes.merge(row.predictedClass(), 1, Integer::sum);
            html.append("<section class=\"panel breakdown\"><h2>Predicted classes on this page</h2><ul>");
            classes.forEach((name, count) -> html.append("<li>").append(escape(name)).append(" <strong>").append(count).append("</strong></li>"));
            html.append("</ul>");
            if (!status.equals("unflagged")) {
                rows.stream().filter(PredictionStore.Result::alert).findFirst().ifPresent(row ->
                        html.append("<p class=\"recent-flag\">Most recent flag on this page · <strong>")
                                .append(escape(row.predictedClass())).append("</strong> · <a href=\"")
                                .append(escape(recordUrl(current, row.recordId()))).append("\">")
                                .append(escape(row.recordId())).append("</a></p>"));
            }
            html.append("</section>");
        }
        html.append("<section class=\"panel\"><div class=\"table-head\"><div><h2>")
                .append(older ? "Earlier predictions" : "Latest predictions")
                .append("</h2><p>Updated ").append(refreshTime).append(" UTC</p></div><div class=\"actions\">")
                .append(link(current, "Refresh"));
        if (!older) {
            if (live) html.append("<a class=\"button live-on\" href=\"").append(escape(latest)).append("\">Pause live updates · 10s</a>");
            else html.append(link(latest + "&live=1", "Start live updates · 10s"));
        }
        html.append("</div></div>");
        html.append("<nav class=\"status-filter\" aria-label=\"Filter predictions on this page\"><span>Show on this page</span>");
        for (String option : STATUSES) {
            html.append("<a class=\"").append(option.equals("flagged") ? "button flagged-filter" : "button")
                    .append("\" href=\"").append(escape(filterUrl(runUrl, option) + position)).append("\"");
            if (option.equals(status)) html.append(" aria-current=\"page\"");
            html.append(">").append(Character.toUpperCase(option.charAt(0))).append(option.substring(1)).append("</a>");
        }
        html.append("</nav>");
        var visible = rows.stream().filter(row -> status.equals("all") || row.alert() == status.equals("flagged")).toList();
        if (rows.isEmpty()) {
            html.append("<p class=\"empty\">").append(older ? "No more predictions on this page." :
                    "No predictions stored for this run yet. Check the run ID or refresh after the worker saves a result.")
                    .append("</p>");
        } else if (visible.isEmpty()) {
            html.append("<p class=\"empty\">No ").append(status).append(" predictions on this page.</p>");
        } else {
            html.append("""
                    <div class="table-scroll" tabindex="0" role="region" aria-label="Stored predictions">
                    <table><thead><tr><th>Record ID</th><th>Prediction</th><th>Status</th><th>Model version</th>
                    <th>Stored (UTC)</th><th scope="col">Details</th></tr></thead><tbody>
                    """);
            for (var row : visible) {
                String href = escape(recordUrl(current, row.recordId()));
                String id = escape(row.recordId());
                html.append("<tr><td class=\"id\"><a href=\"").append(href).append("\">").append(id).append("</a></td><td>")
                        .append(escape(row.predictedClass())).append("</td><td>")
                        .append(row.alert() ? "<span class=\"pill alert\">Flagged</span>" : "<span class=\"pill ok\">Normal</span>")
                        .append("</td><td>").append(escape(row.modelVersion())).append("</td><td class=\"time\">")
                        .append(SAVED_TIME.format(Instant.ofEpochMilli(row.storedAtMillis())))
                        .append("</td><td><a class=\"button record-link\" href=\"").append(href)
                        .append("\" aria-label=\"Details for ").append(id).append("\">Details</a></td></tr>");
            }
            html.append("</tbody></table></div>");
        }
        html.append("</section><nav aria-label=\"Results pages\" class=\"pages\">");
        if (older) html.append(link(latest, "Back to latest"));
        if (newer != null) html.append(link(latest + "&cursor=" + encode(ResultsHttp.encodeCursor(newer)), "← Newer results"));
        if (page.next() != null) html.append(link(latest + "&cursor=" + encode(ResultsHttp.encodeCursor(page.next())), "Older results"));
        html.append(link("#top", "↑ Back to top"));
        html.append("</nav>");
        return html.toString();
    }

    private static String filterUrl(String runUrl, String status) {
        return status.equals("all") ? runUrl : runUrl + "&status=" + status;
    }

    private static String metric(String label, long count, String style) {
        return "<div class=\"" + style + "\"><dt>" + label + "</dt><dd>" + count + "</dd></div>";
    }

    private static String notice(String message, String retry) {
        return "<section class=\"panel notice\" role=\"alert\"><h2>Unable to show results</h2><p>" + escape(message)
                + "</p>" + link(retry, retry.equals("/") ? "Open a run" : "Try again") + "</section>";
    }

    static String link(String href, String title) {
        return "<a class=\"button\" href=\"" + escape(href) + "\">" + title + "</a>";
    }

    static String encode(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static Map<String, String> parameters(String query) {
        var args = new HashMap<String, String>();
        if (query == null || query.isEmpty()) return args;
        for (String part : query.split("&", -1)) {
            var pair = part.split("=", 2);
            if (pair.length != 2 || !Set.of("run", "record", "cursor", "live", "status", "afterRun", "afterRecord",
                    "compare", "count", "pairs").contains(pair[0])
                    || args.putIfAbsent(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8)) != null) {
                throw new IllegalArgumentException("Invalid dashboard address.");
            }
        }
        return args;
    }

    static void page(HttpExchange exchange, int status, boolean live, String content) throws IOException {
        String action = "<nav class=\"actions main-nav\" aria-label=\"Dashboard\">" + link("/", "All replays")
                + link("/?pairs=1", "Saved comparisons")
                + (ReplayPanel.enabled() ? "<a class=\"button start-replay\" href=\"/replay\">Start / view replay</a>" : "") + "</nav>";
        String html = """
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                %s<title>Analyst dashboard · UG-31</title><link rel="stylesheet" href="/dashboard.css"></head>
                <body id="top"><header><div class="wrap brand"><span class="mark" aria-hidden="true"></span>
                <strong>UG-31</strong><span class="divider" aria-hidden="true"></span>Cloud IDS</div></header>
                <main class="wrap"><div class="dashboard-heading"><h1>Analyst dashboard</h1>%s</div>%s</main></body></html>
                """.formatted(live ? "<meta http-equiv=\"refresh\" content=\"10\">" : "", action, content);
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
