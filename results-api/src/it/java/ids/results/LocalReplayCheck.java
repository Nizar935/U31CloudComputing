package ids.results;

import ids.ingest.LocalReceiver;
import ids.model.IdsModel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

public final class LocalReplayCheck {
    private record Message(String runId, String recordId, Map<String, String> features) {}

    public static void main(String[] args) throws Exception {
        String run = args[0];
        Path csv = Path.of("data", "UNSW-NB15_4.csv");
        Path artifact = Path.of("ug31-cloud-ids", "models", "ids-model.bin");
        var model = IdsModel.load(artifact);
        String version = "forest-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(artifact)), 0, 6);
        var queue = Files.createTempDirectory("ug31-replay-");
        var receiver = LocalReceiver.start(0, queue);
        try (var db = ResultsApp.localClient(System.getenv().getOrDefault("DYNAMODB_LOCAL_URL", "http://127.0.0.1:8000"))) {
            String table = System.getenv().getOrDefault("RESULTS_TABLE", "ug31-results");
            PredictionStore.createTable(db, table);
            var store = new PredictionStore(db, table);
            String endpoint = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/records";
            var replay = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), "ids.replay.TrafficReplay",
                    csv.toString(), run, "12", "10", endpoint).inheritIO().start();
            if (replay.waitFor() != 0) throw new IllegalStateException("Replay failed");
            var counts = new TreeMap<String, Integer>();
            try (var files = Files.list(queue)) {
                var queued = files.filter(p -> p.toString().endsWith(".json")).toList();
                if (queued.size() != 12) throw new IllegalStateException("Expected 12 queued rows, got " + queued.size());
                for (var file : queued) {
                    var message = ResultsHttp.JSON.readValue(file.toFile(), Message.class);
                    if (!run.equals(message.runId())) throw new IllegalStateException("Run ID changed in transit");
                    String predicted = model.predict(message.features());
                    store.save(run, message.recordId(), version, predicted);
                    counts.merge(predicted, 1, Integer::sum);
                }
            }
            if (!ResultsApp.checkRun(store, run, csv.getFileName().toString(), 12)) throw new IllegalStateException("Incomplete run");
            System.out.println(version + " predictions: " + counts);
        } finally {
            receiver.stop(0);
            try (var files = Files.list(queue)) {
                for (var file : files.toList()) Files.delete(file);
            }
            Files.delete(queue);
        }
    }
}
