package ids.replay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import ids.data.HeldOutReplay;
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
    private static final String INPUT_HASH = "003a50e3782c06667c30d40f5e5b5d32cfd0d92cffe118ea404a050447adb716";
    private static final String ANSWER_HASH = "cdfc8e3f7a38f6f8a589ad585310e798f75d027de1b1c9ec03686633197ace24";
    private static final int MAX_BODY = 5 * 1024 * 1024;
    private static final List<String> CLASSES = List.of("Normal", "Generic", "Exploits", "Fuzzers", "DoS",
            "Reconnaissance", "Analysis", "Backdoor", "Shellcode", "Worms");
    private final List<String> labels;

    record Pair(String[] baseline, String[] selected) {}
    record Score(double accuracy, double precision, double recall, double f1, Double macroFar) {}
    record Report(Score baseline, Score selected, List<String> actual, List<String> missing) {}

    ReplayScores(List<String> labels) { this.labels = List.copyOf(labels); }

    private static void verify(Path file, String hash) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var stream = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = stream.read(buffer)) != -1; ) digest.update(buffer, 0, n);
        }
        if (!hash.equals(HexFormat.of().formatHex(digest.digest()))) throw new IOException("Unexpected seed-42 file");
    }

    static ReplayScores load(Path traffic, Path answers) throws Exception {
        verify(traffic, INPUT_HASH);
        verify(answers, ANSWER_HASH);
        var labels = new java.util.ArrayList<String>(HeldOutReplay.LIMIT);
        try (var reader = Files.newBufferedReader(answers)) {
            for (String line; (line = reader.readLine()) != null; ) {
                String prefix = "heldout-42.csv:" + (labels.size() + 1) + ",";
                if (!line.startsWith(prefix)) throw new IOException("Unexpected record order");
                int index = CLASSES.indexOf(line.substring(prefix.length()));
                if (index < 0) throw new IOException("Unexpected class");
                labels.add(CLASSES.get(index));
            }
        }
        if (labels.size() != HeldOutReplay.LIMIT) throw new IOException("Incomplete scoring data");
        return new ReplayScores(labels);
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
