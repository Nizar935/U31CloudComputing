package ids.replay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import ids.data.UnswLoader;
import ids.eval.Metrics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/** The dashboard submits stored predictions on loopback. No ground truth goes through the queue. */
final class ReplayScores {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SHA256 = "86790359f8f51989f6cbe30a6231e20a162c67268ccc3ef80bcae35163f8a358";
    private static final int MAX_BODY = 512 * 1024;
    private static final List<String> CLASSES = List.of("Normal", "Generic", "Exploits", "Fuzzers", "DoS",
            "Reconnaissance", "Analysis", "Backdoor", "Shellcode", "Worms");
    private final List<String> labels;

    record Pair(String[] baseline, String[] selected) {}
    record Score(double accuracy, double precision, double recall, double f1, Double macroFar) {}
    record Report(Score baseline, Score selected, List<String> actual, List<String> missing) {}

    ReplayScores(List<String> labels) { this.labels = List.copyOf(labels); }

    static ReplayScores load(Path file) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
        if (!SHA256.equals(HexFormat.of().formatHex(digest))) throw new IOException("Unexpected seed-42 replay file");
        return new ReplayScores(Files.readAllLines(file).stream()
                .map(line -> UnswLoader.cleanLabel(line.split(",", -1)[47], false)).toList());
    }

    Report compare(Pair pair) {
        if (pair == null || pair.baseline() == null || pair.selected() == null || pair.baseline().length == 0
                || pair.baseline().length != pair.selected().length || pair.baseline().length > labels.size()) {
            throw new IllegalArgumentException("Expected one prediction per model and row");
        }
        var actual = labels.subList(0, pair.baseline().length);
        var missing = CLASSES.stream().filter(c -> !actual.contains(c)).toList();
        int[] truth = actual.stream().mapToInt(CLASSES::indexOf).toArray();
        return new Report(score(truth, pair.baseline()), score(truth, pair.selected()), actual, missing);
    }

    private static Score score(int[] truth, String[] predictions) {
        int[] predicted = Arrays.stream(predictions).mapToInt(c -> c == null ? -1 : CLASSES.indexOf(c)).toArray();
        if (Arrays.stream(predicted).anyMatch(i -> i < 0)) throw new IllegalArgumentException("Unknown prediction");
        var metrics = new Metrics(truth, predicted, CLASSES.size());
        boolean oneClass = Arrays.stream(truth).allMatch(c -> c == truth[0]);
        return new Score(metrics.accuracy(), metrics.weightedPrecision(), metrics.weightedRecall(),
                metrics.weightedF1(), oneClass ? null : metrics.macroFar());
    }

    void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); return; }
            byte[] input = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
            if (input.length > MAX_BODY) { exchange.sendResponseHeaders(413, -1); return; }
            byte[] body;
            try {
                body = JSON.writeValueAsBytes(compare(JSON.readValue(input, Pair.class)));
            } catch (IllegalArgumentException | IOException invalid) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
