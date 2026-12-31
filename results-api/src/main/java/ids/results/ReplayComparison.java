package ids.results;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static ids.results.Dashboard.escape;
import static ids.results.Dashboard.link;

record ReplayComparison(String batch, int count, int rate) {
    private static final String ALL = "all-features";
    private static final String SELECTED = "selected-features";
    private static final Pattern BATCH = Pattern.compile("(?:h42-)?[0-9a-f]{8}-[0-9a-f]{3}(?:-n([1-9][0-9]{0,5})-r([1-9][0-9]{0,2}))?");

    static ReplayComparison parse(String batch, String originalCount) {
        var match = BATCH.matcher(batch);
        if (!match.matches() || (match.group(1) != null && originalCount != null)
                || (batch.startsWith("h42-") && match.group(1) == null)) {
            throw new IllegalArgumentException("Choose a paired replay from the dashboard.");
        }
        String size = match.group(1) == null ? originalCount : match.group(1);
        int rate = match.group(2) == null ? 0 : Integer.parseInt(match.group(2));
        boolean heldOut = batch.startsWith("h42-");
        if (size == null || !size.matches("[1-9][0-9]{0,5}") || Integer.parseInt(size) > (heldOut ? 128_089 : 1000)
                || rate > (heldOut ? ReplayPanel.MAX_RATE : 50)) {
            throw new IllegalArgumentException("Check the original replay size and rate.");
        }
        return new ReplayComparison(batch, Integer.parseInt(size), rate);
    }

    String url() {
        return "/?compare=" + batch + (rate == 0 ? "&count=" + count : "");
    }

    static ReplayComparison fromRun(String run) {
        if (!run.startsWith(ALL + "-h42-") && !run.startsWith(SELECTED + "-h42-")) return null;
        try {
            return parse(run.substring(run.indexOf("h42-")), null);
        } catch (IllegalArgumentException singleRun) {
            return null;
        }
    }

    String modelLinks() {
        return link("/?run=" + ALL + "-" + batch, "All features")
                + link("/?run=" + SELECTED + "-" + batch, "GOA-GA")
                + link(url(), "Compare models");
    }

    String otherModel(String run, String record) {
        boolean all = run.startsWith(ALL + "-");
        String address = "/?run=" + (all ? SELECTED : ALL) + "-" + batch;
        if (record != null) address += "&record=" + Dashboard.encode(record);
        return link(address, "Switch to " + (all ? "GOA-GA" : "all features"));
    }

    static String control(String run, PredictionStore store, boolean checkOlderPair) {
        boolean all = run.startsWith(ALL + "-");
        if (!all && !run.startsWith(SELECTED + "-")) return "";
        String batch = run.substring((all ? ALL : SELECTED).length() + 1);
        var match = BATCH.matcher(batch);
        if (!match.matches()) return "";
        if (match.group(1) != null) return link("/?compare=" + batch, "Compare models");

        // Older paired IDs did not record the original count. Never assume two partial runs are complete.
        if (!checkOlderPair || batch.startsWith("h42-") || store.recent((all ? SELECTED : ALL) + "-" + batch, 1, null).results().isEmpty()) {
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
        boolean heldOut = batch.startsWith("h42-");
        String file = heldOut ? "heldout-42.csv" : "UNSW-NB15_4.csv";
        var a = ReplayReport.read(store, ALL + "-" + batch, file, count, (n, label) -> baseline[n - 1] = label);
        var b = ReplayReport.read(store, SELECTED + "-" + batch, file, count, (n, label) -> selected[n - 1] = label);
        String heading = """
                <nav class="actions compare-nav" aria-label="Replay navigation"><strong>View predictions</strong>%s%s</nav>
                <section class="panel comparison"><div class="table-head"><div>
                <span class="label">UNSW-NB15 · %s · %s</span><h2>Model comparison</h2>
                <p>%d records per model · %s</p></div>%s</div>
                """.formatted(link("/?run=" + a.run(), "All features"),
                link("/?run=" + b.run(), "GOA-GA selected features"), heldOut ? "Held-out sample · Seed 42" : "File 4", batch, count,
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

        var scores = heldOut ? ReplayPanel.scores(baseline, selected) : null;
        var rows = new StringBuilder();
        int differences = 0;
        for (int i = 0; i < count; i++) {
            if (baseline[i].equals(selected[i])) continue;
            differences++;
            if (differences > 100) continue;
            String id = file + ":" + (i + 1);
            rows.append("<tr><th scope=\"row\" class=\"id\">").append(file).append(":<wbr>").append(i + 1);
            if (scores != null) rows.append("<br>Actual · ").append(escape(scores.actual().get(i)));
            rows.append("</th><td>")
                    .append(prediction(a.run(), id, baseline[i])).append("</td><td>")
                    .append(prediction(b.run(), id, selected[i])).append("</td></tr>");
        }

        var metrics = new StringBuilder();
        metrics.append(metric("Records matched", a.matched(), b.matched()))
                .append(metric("Flagged", a.flagged(), b.flagged()));
        String note = "This sample may include training records. The counts below show how often the models agreed. Accuracy needs labelled, held-out records.";
        if (heldOut) note = "Scores unavailable. Open this pair in a replay session with the verified test labels.";
        if (scores != null) {
            var left = scores.baseline();
            var right = scores.selected();
            metrics.append(metric("Accuracy", percent(left.accuracy()), percent(right.accuracy())))
                    .append(metric("Weighted precision", percent(left.precision()), percent(right.precision())))
                    .append(metric("Weighted recall", percent(left.recall()), percent(right.recall())))
                    .append(metric("Weighted F1", percent(left.f1()), percent(right.f1())))
                    .append(metric("Macro false alarm rate", percent(left.macroFar()), percent(right.macroFar())));
            note = "Scores cover these " + count + " rows out of 128,089 held-out records. False alarm rate averages the classes present.";
            if (!scores.missing().isEmpty()) note += " Absent classes · " + escape(String.join(", ", scores.missing())) + ".";
        }
        if (a.timed() && b.timed()) {
            metrics.append(metric("Mean latency", ms(a.latency().getAverage()), ms(b.latency().getAverage())))
                    .append(metric("95th percentile latency", ms(a.p95()), ms(b.p95())))
                    .append(metric("Peak latency", ms(a.latency().getMax()), ms(b.latency().getMax())))
                    .append(metric("Replay window", seconds(a), seconds(b)))
                    .append(metric("Observed throughput", throughput(a), throughput(b)));
            if (a.workers() > 0 && b.workers() > 0) {
                metrics.append(metric("Workers saving results", a.workers(), b.workers()));
            }
        }
        String explanation = a.timed() && b.timed()
                ? "Latency runs from SQS arrival to just before the DynamoDB write. Throughput uses the first arrival and the last pre-write timestamp. The sender rate can limit throughput."
                : "Timing is unavailable because one or more records have missing or inconsistent timestamps.";
        String usage = heldOut && a.timed() && b.timed() && WorkerMetrics.enabled()
                ? usagePanel(a, b, WorkerMetrics.load(a, b)) : "";
        return heading + """
                <nav class="actions jumps" aria-label="Comparison sections">
                <a class="button" href="#metrics">Scores &amp; timing</a>%s
                <a class="button" href="#differences">Differences (%d)</a></nav>
                <div id="metrics"></div>
                """.formatted(usage.isEmpty() ? "" : link("#usage", "CPU &amp; cost"), differences)
                + table("Measure", metrics.toString()) + """
                <div class="comparison-note"><p>%s</p>
                <p>%s</p></div></section>%s
                <section class="panel comparison" id="differences"><div class="table-head"><div><h2>Prediction differences</h2>
                <p>Same class on %d of %d records · %d different</p></div><a class="button" href="#top">↑ Back to top</a></div>%s</section>
                """.formatted(explanation, note, usage, count - differences, count, differences,
                differences == 0 ? "<p class=\"empty\">Both models gave the same prediction for every record.</p>"
                        : (differences > 100 ? "<p>Showing the first 100 differences. Scores include all records.</p>" : "")
                        + table("Record ID", rows.toString())) + link("#top", "↑ Back to top");
    }

    String usagePanel(ReplayReport a, ReplayReport b, Map<Long, WorkerMetrics.Sample> data) {
        var left = WorkerMetrics.estimate(a.firstQueued(), a.lastStored(), count, data);
        var right = WorkerMetrics.estimate(b.firstQueued(), b.lastStored(), count, data);
        String values = metric("Mean worker CPU", cpu(left), cpu(right))
                + metric("Full minutes sampled", minutes(left), minutes(right))
                + metric("Est. worker cost / 10,000 records", dollars(left), dollars(right));
        String status = "";
        if (left == null || right == null) {
            status = "<p>Each model needs a full UTC minute of CloudWatch data. For a longer test try 10,000 rows at 50 records/s. "
                    + "Recent readings can take a few minutes. Older readings may have expired.</p>";
        } else if (left.minTasks() != left.maxTasks() || right.minTasks() != right.maxTasks()
                || left.maxTasks() != right.maxTasks()) {
            status = "<p>Worker counts varied. Repeat with a fixed worker count before drawing speed or cost conclusions.</p>";
        }
        return """
                <section id="usage" class="panel comparison"><div class="table-head"><div>
                <span class="label">AWS London · CloudWatch</span><h2>Worker CPU and cost</h2></div>%s</div>%s
                <div class="comparison-note">%s<details><summary>How we estimate cost</summary>
                <p>We average reserved capacity across complete minutes within each replay, including the number of running workers.
                We multiply by the replay duration and scale to 10,000 records. London Linux x86 Fargate rates
                are $0.04656 per vCPU-hour and $0.00511 per GB-hour (December 2026).</p>
                <p>This estimates active worker compute only. Startup, idle time, the dashboard, other AWS services and credits are excluded.
                Small samples and overlapping traffic can skew estimates.</p></details></div></section>
                """.formatted(link(url() + "#usage", "Refresh metrics"), table("Measure", values), status);
    }

    private static String cpu(WorkerMetrics.Usage u) {
        return u == null ? "Unavailable" : String.format(Locale.ROOT, "%.2f%%", u.cpuPercent());
    }
    private static String dollars(WorkerMetrics.Usage u) {
        return u == null ? "Unavailable" : String.format(Locale.ROOT, "$%.6f", u.perTenThousand());
    }
    private static String minutes(WorkerMetrics.Usage u) {
        return u == null ? "—" : Integer.toString(u.minutes());
    }
    private static String seconds(ReplayReport r) {
        return String.format(Locale.ROOT, "%.2f s", r.windowMillis() / 1000.0);
    }

    private static String percent(Double value) {
        return value == null ? "Needs two classes" : String.format(Locale.ROOT, "%.2f%%", 100 * value);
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
