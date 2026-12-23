package ids.results;

import ids.ingest.LocalReceiver;
import ids.model.IdsModel;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.DigestInputStream;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

public final class LocalReplayCheck {
    private record Message(String runId, String recordId, Map<String, String> features) {}

    public static void main(String[] args) throws Exception {
        if (args.length > 5) throw new IllegalArgumentException("Usage: [run-id [raw.csv [rows [records-per-second [team-model.bin]]]]]");
        String run = args.length > 0 ? args[0] : "model-check";
        Path csv = args.length > 1 ? Path.of(args[1]) : Path.of("data", "UNSW-NB15_4.csv");
        int expected = args.length > 2 ? Integer.parseInt(args[2]) : 12;
        double rate = args.length > 3 ? Double.parseDouble(args[3]) : 10;
        if (run.isBlank() || expected < 1 || !Double.isFinite(rate) || rate <= 0 || !Files.isRegularFile(csv)) {
            throw new IllegalArgumentException("Supply a run ID, a readable raw CSV, a positive row count and a positive finite rate");
        }
        Path artifact = args.length > 4 ? Path.of(args[4]) : Path.of("ug31-cloud-ids", "models", "ids-model.bin");
        var model = IdsModel.load(artifact);
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = new DigestInputStream(Files.newInputStream(artifact), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        String version = "forest-" + HexFormat.of().formatHex(digest.digest(), 0, 6);
        var queue = Files.createTempDirectory("ug31-replay-");
        var receiver = LocalReceiver.start(0, queue);
        try (var db = ResultsApp.localClient(System.getenv().getOrDefault("DYNAMODB_LOCAL_URL", "http://127.0.0.1:8000"))) {
            String table = System.getenv().getOrDefault("RESULTS_TABLE", "ug31-results");
            PredictionStore.createTable(db, table);
            var store = new PredictionStore(db, table);
            boolean existing = !store.recent(run, 1, null).results().isEmpty();
            String endpoint = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/records";
            var replay = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), "ids.replay.TrafficReplay",
                    csv.toString(), run, String.valueOf(expected), String.valueOf(rate), endpoint).inheritIO().start();
            var counts = new TreeMap<String, Integer>();
            int processed = 0;
            try {
                boolean senderFinished;
                do {
                    senderFinished = replay.waitFor(40, TimeUnit.MILLISECONDS);
                    // The receiver publishes a complete JSON file by atomic rename.
                    try (var files = Files.newDirectoryStream(queue, "*.json")) {
                        for (var file : files) {
                            long queuedAt = Files.getLastModifiedTime(file).toMillis();
                            var message = ResultsHttp.JSON.readValue(file.toFile(), Message.class);
                            if (!run.equals(message.runId())) throw new IllegalStateException("Run ID changed in transit");
                            String predicted = model.predict(message.features());
                            store.save(run, message.recordId(), version, predicted, queuedAt);
                            Files.delete(file);
                            counts.merge(predicted, 1, Integer::sum);
                            processed++;
                        }
                    }
                } while (!senderFinished);
                if (replay.exitValue() != 0) throw new IllegalStateException("Replay failed");
            } finally {
                if (replay.isAlive()) {
                    replay.destroyForcibly();
                    replay.waitFor();
                }
            }
            if (processed != expected) throw new IllegalStateException("Expected " + expected + " queued rows, processed " + processed);
            var report = ReplayReport.read(store, run, csv.getFileName().toString(), expected);
            report.printCounts();
            if (!report.complete()) throw new IllegalStateException("Incomplete run");
            System.out.println(version + " predictions: " + counts);
            if (existing) System.out.println("Run ID already used. Use a fresh ID for a new timing measurement.");
            else report.printTiming();
        } finally {
            receiver.stop(0);
            try (var files = Files.newDirectoryStream(queue)) {
                for (var file : files) Files.delete(file);
            }
            Files.delete(queue);
        }
    }
}
