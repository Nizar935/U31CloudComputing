package ids.results;

import java.util.BitSet;
import java.util.LongSummaryStatistics;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BiConsumer;

record ReplayReport(String run, int expected, int matched, long unexpected, long flagged, String model,
                    boolean mixedModels, LongSummaryStatistics latency, long windowMillis) {
    static ReplayReport read(PredictionStore store, String run, String filename, int expected) {
        return read(store, run, filename, expected, (number, prediction) -> {});
    }

    static ReplayReport read(PredictionStore store, String run, String filename, int expected,
                             BiConsumer<Integer, String> onPrediction) {
        if (filename.isBlank() || expected < 1) throw new IllegalArgumentException("Supply a CSV filename and a positive sent count");
        String prefix = filename + ":";
        BitSet seen = new BitSet();
        long other = 0, flagged = 0, firstQueued = Long.MAX_VALUE, lastStored = Long.MIN_VALUE;
        String model = null;
        boolean mixed = false;
        var latency = new LongSummaryStatistics();
        for (var row : store.reportRows(run)) {
            if (row.get("alert").bool()) flagged++;
            String id = row.get("recordId").s();
            int n = rowNumber(id, prefix);
            if (n < 1 || n > expected || seen.get(n - 1)) {
                other++;
                continue;
            }
            seen.set(n - 1);
            onPrediction.accept(n, row.get("predictedClass").s());
            String version = row.get("modelVersion").s();
            if (model == null) model = version;
            mixed |= !Objects.equals(model, version);
            if (row.containsKey("queuedAtMillis") && row.containsKey("latencyMs")) {
                long queued = Long.parseLong(row.get("queuedAtMillis").n());
                long stored = Long.parseLong(row.get("storedAtMillis").n());
                long elapsed = Long.parseLong(row.get("latencyMs").n());
                if (queued > 0 && stored >= queued && stored - queued == elapsed) {
                    latency.accept(elapsed);
                    firstQueued = Math.min(firstQueued, queued);
                    lastStored = Math.max(lastStored, stored);
                }
            }
        }
        long window = latency.getCount() == 0 ? 0 : lastStored - firstQueued;
        return new ReplayReport(run, expected, seen.cardinality(), other, flagged, model, mixed, latency, window);
    }

    private static int rowNumber(String id, String prefix) {
        if (!id.startsWith(prefix)) return 0;
        try {
            int number = Integer.parseInt(id.substring(prefix.length()));
            return id.equals(prefix + number) ? number : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    boolean complete() { return matched == expected && unexpected == 0; }

    boolean timed() { return complete() && !mixedModels && latency.getCount() == expected; }

    double throughput() { return expected * 1000.0 / windowMillis; }

    void printCounts() {
        System.out.printf("Run %s | expected %d | matched %d | missing %d | unexpected %d | flagged %d%n",
                run, expected, matched, expected - matched, unexpected, flagged);
    }

    void printTiming() {
        if (!timed()) {
            throw new IllegalStateException("Timing unavailable for " + run + ": need all expected IDs, one model and a valid queue timestamp and latency for every row (timed "
                    + latency.getCount() + "/" + expected + ")");
        }
        System.out.printf(Locale.ROOT, "%s | %s | mean queue-to-prewrite %.2f ms | max %d ms | window %d ms",
                run, model, latency.getAverage(), latency.getMax(), windowMillis);
        if (windowMillis > 0) System.out.printf(Locale.ROOT, " | %.2f records/s", throughput());
        else System.out.print(" | rate unavailable (below clock resolution)");
        System.out.println();
    }

    static void compare(ReplayReport baseline, ReplayReport selected) {
        baseline.printCounts();
        selected.printCounts();
        if (baseline.run.equals(selected.run) || Objects.equals(baseline.model, selected.model)) {
            throw new IllegalArgumentException("Use separate run IDs and distinct model versions for the comparison");
        }
        baseline.printTiming();
        selected.printTiming();
        System.out.printf(Locale.ROOT, "Selected minus baseline mean queue-to-prewrite: %+.2f ms%n",
                selected.latency.getAverage() - baseline.latency.getAverage());
    }
}
