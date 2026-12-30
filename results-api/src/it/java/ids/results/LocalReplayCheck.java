package ids.results;

import ids.cloud.LocalBatchWorker;
import ids.data.UnswLoader;
import ids.ingest.LocalReceiver;
import ids.model.IdsModel;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

public final class LocalReplayCheck {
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
            var worker = new LocalBatchWorker(db, table, model, version);
            boolean existing = !store.recent(run, 1, null).results().isEmpty();
            String endpoint = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/records";
            var replay = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), "ids.replay.TrafficReplay",
                    csv.toString(), run, String.valueOf(expected), String.valueOf(rate), endpoint).inheritIO().start();
            int processed = 0;
            try {
                boolean senderFinished;
                do {
                    senderFinished = replay.waitFor(40, TimeUnit.MILLISECONDS);
                    // The receiver publishes a complete JSON file by atomic rename.
                    try (var files = Files.newDirectoryStream(queue, "*.json")) {
                        var batch = new ArrayList<Path>(10);
                        for (var file : files) {
                            batch.add(file);
                            if (batch.size() == 10) {
                                processed += worker.process(batch);
                                batch.clear();
                            }
                        }
                        if (!batch.isEmpty()) processed += worker.process(batch);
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
            if (report.mixedModels() || !version.equals(report.model())) {
                throw new IllegalStateException("Run contains results from another model. Use a fresh run ID.");
            }
            verifyPredictions(store, run, csv, expected, model);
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

    // Check each worker result against the original CSV after the timed replay has finished.
    private static void verifyPredictions(PredictionStore store, String run, Path csv, int expected,
                                          IdsModel model) throws IOException {
        var columns = UnswLoader.columns(Path.of("data", "NUSW-NB15_features.csv"));
        var counts = new TreeMap<String, Integer>();
        try (var reader = Files.newBufferedReader(csv)) {
            for (int row = 1; row <= expected; row++) {
                String id = csv.getFileName() + ":" + row;
                String line = reader.readLine();
                if (line == null) throw new IOException("Missing CSV row " + id);
                var fields = UnswLoader.record(columns, line);
                fields.remove("Label");
                fields.remove("attack_cat");
                String prediction = model.predict(fields);
                var saved = store.get(run, id).orElseThrow();
                if (!prediction.equals(saved.predictedClass()) || saved.alert() != IdsModel.isAttack(prediction)) {
                    throw new IllegalStateException("Prediction or alert differs for " + id);
                }
                counts.merge(prediction, 1, Integer::sum);
            }
        }
        System.out.println("Verified " + expected + " predictions against the saved model: " + counts);
    }
}
