package ids.results;

import java.util.Locale;
import java.util.regex.Pattern;

import static ids.results.Dashboard.escape;
import static ids.results.Dashboard.link;

record ReplayComparison(String batch, int count, int rate) {
    private static final String FILE = "UNSW-NB15_4.csv";
    private static final String ALL = "all-features";
    private static final String SELECTED = "selected-features";
    private static final Pattern BATCH = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{3}(?:-n([1-9][0-9]{0,3})-r([1-9][0-9]?))?");

    static ReplayComparison parse(String batch, String originalCount) {
        var match = BATCH.matcher(batch);
        if (!match.matches() || (match.group(1) != null && originalCount != null)) {
            throw new IllegalArgumentException("Choose a paired replay from the dashboard.");
        }
        String size = match.group(1) == null ? originalCount : match.group(1);
        int rate = match.group(2) == null ? 0 : Integer.parseInt(match.group(2));
        if (size == null || !size.matches("[1-9][0-9]{0,3}") || Integer.parseInt(size) > 1000 || rate > 50) {
            throw new IllegalArgumentException("Check the original replay size and rate.");
        }
        return new ReplayComparison(batch, Integer.parseInt(size), rate);
    }

    String url() {
        return "/?compare=" + batch + (rate == 0 ? "&count=" + count : "");
    }

    static String control(String run, PredictionStore store, boolean checkOlderPair) {
        boolean all = run.startsWith(ALL + "-");
        if (!all && !run.startsWith(SELECTED + "-")) return "";
        String batch = run.substring((all ? ALL : SELECTED).length() + 1);
        var match = BATCH.matcher(batch);
        if (!match.matches()) return "";
        if (match.group(1) != null) return link("/?compare=" + batch, "Compare models");

        // Older paired IDs did not record the original count. Never assume two partial runs are complete.
        if (!checkOlderPair || store.recent((all ? SELECTED : ALL) + "-" + batch, 1, null).results().isEmpty()) {
            return "";
        }
        return """
                <form class="compare-older" method="get" action="/">
                <input type="hidden" name="compare" value="%s">
                <label>Original records per run<input name="count" type="number" min="1" max="1000" required></label>
                <button type="submit">Compare models</button></form>
                """.formatted(batch);
    }

    String render(PredictionStore store) {
        String[] baseline = new String[count], selected = new String[count];
        var a = ReplayReport.read(store, ALL + "-" + batch, FILE, count, (n, label) -> baseline[n - 1] = label);
        var b = ReplayReport.read(store, SELECTED + "-" + batch, FILE, count, (n, label) -> selected[n - 1] = label);
        String heading = """
                <nav class="actions compare-nav" aria-label="Replay navigation">%s%s%s</nav>
                <section class="panel comparison"><div class="table-head"><div>
                <span class="label">UNSW-NB15 · File 4 · %s</span><h2>Model comparison</h2>
                <p>%d records per model · %s</p></div>%s</div>
                """.formatted(link("/", "← All replays"), link("/?run=" + a.run(), "All features"),
                link("/?run=" + b.run(), "GOA-GA selected features"), batch, count,
                rate == 0 ? "Count entered manually · Original rate unknown" : "Target " + rate + " records/s",
                link(url(), "Refresh"));

        boolean invalid = invalidRun(a, ALL) || invalidRun(b, SELECTED);
        if (invalid || !a.complete() || !b.complete()) {
            String reason = invalid ? "Check the record IDs, model versions and original record count."
                    : "Refresh after both runs have stored every expected record.";
            return heading + """
                    <div class="empty"><h2>Comparison unavailable</h2>
                    <p>All features · %d of %d matched. GOA-GA · %d of %d matched.</p>
                    <p>%s</p></div></section>
                    """.formatted(a.matched(), count, b.matched(), count, reason);
        }

        var rows = new StringBuilder();
        int differences = 0;
        for (int i = 0; i < count; i++) {
            if (baseline[i].equals(selected[i])) continue;
            differences++;
            String id = FILE + ":" + (i + 1);
            rows.append("<tr><th scope=\"row\" class=\"id\">").append(FILE).append(":<wbr>").append(i + 1).append("</th><td>")
                    .append(prediction(a.run(), id, baseline[i])).append("</td><td>")
                    .append(prediction(b.run(), id, selected[i])).append("</td></tr>");
        }

        var metrics = new StringBuilder();
        metrics.append(metric("Records matched", a.matched(), b.matched()))
                .append(metric("Flagged", a.flagged(), b.flagged()));
        if (a.timed() && b.timed()) {
            metrics.append(metric("Mean latency", ms(a.latency().getAverage()), ms(b.latency().getAverage())))
                    .append(metric("Peak latency", ms(a.latency().getMax()), ms(b.latency().getMax())))
                    .append(metric("Observed throughput", throughput(a), throughput(b)));
        }
        String explanation = a.timed() && b.timed()
                ? "Latency runs from SQS arrival to just before the DynamoDB write. Throughput uses the first arrival and the last pre-write timestamp. The sender rate can limit throughput."
                : "Timing is unavailable because one or more records have missing or inconsistent timestamps.";
        return heading + table("Measure", metrics.toString()) + """
                <div class="comparison-note"><p>%s</p>
                <p>This sample may include training records. The counts below show how often the models agreed. Accuracy needs labelled, held-out records.</p></div></section>
                <section class="panel comparison"><div class="table-head"><div><h2>Prediction differences</h2>
                <p>Same class on %d of %d records · %d different</p></div></div>%s</section>
                """.formatted(explanation, count - differences, count, differences,
                differences == 0 ? "<p class=\"empty\">Both models gave the same prediction for every record.</p>"
                        : table("Record ID", rows.toString()));
    }

    private static boolean invalidRun(ReplayReport report, String model) {
        return report.unexpected() > 0 || report.mixedModels() || (report.matched() > 0 && !model.equals(report.model()));
    }

    private static String prediction(String run, String id, String label) {
        return "<a href=\"/?run=" + run + "&amp;record=" + id + "\">" + escape(label) + "</a>";
    }

    private static String table(String first, String body) {
        return "<div class=\"table-scroll\"><table><thead><tr><th>" + first
                + "</th><th>All features</th><th>GOA-GA selected features</th></tr></thead><tbody>"
                + body + "</tbody></table></div>";
    }

    private static String metric(String label, Object all, Object selected) {
        return "<tr><th scope=\"row\">" + label + "</th><td>" + all + "</td><td>" + selected + "</td></tr>";
    }

    private static String ms(double value) { return String.format(Locale.ROOT, "%.2f ms", value); }

    private static String throughput(ReplayReport report) {
        return report.windowMillis() > 0 ? String.format(Locale.ROOT, "%.2f records/s", report.throughput())
                : "Below clock resolution";
    }
}
