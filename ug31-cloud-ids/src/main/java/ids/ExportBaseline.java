package ids;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ids.balance.Balancer;
import ids.data.MinMaxScaler;
import ids.data.Splitter;
import ids.data.UnswLoader;
import ids.eval.Metrics;
import ids.model.IdsModel;
import ids.model.SmileForest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.stream.IntStream;

/** Rebuild the all-features forest for an existing UNSW-NB15 attack-category experiment. */
public final class ExportBaseline {
    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: ExportBaseline <data-dir> <results.json> <new-model.bin>");
        }
        Path output = Path.of(args[2]);
        if (Files.exists(output)) throw new IllegalArgumentException("Output already exists: " + output);
        JsonNode run = new ObjectMapper().readTree(Path.of(args[1]).toFile());
        if (!run.required("model").asText().equals("smile") || !run.required("data").asText().startsWith("UNSW-NB15")) {
            throw new IllegalArgumentException("Expected a Smile random forest run on raw UNSW-NB15 files");
        }
        long seed = run.required("seed").longValue();
        int trees = run.required("trees").intValue();
        var drop = new HashSet<String>();
        run.required("dropped").forEach(name -> drop.add(name.asText()));
        var options = new UnswLoader.Options("attack_cat", drop, run.required("sample").doubleValue(),
                run.required("minclass").intValue(), seed);
        var data = UnswLoader.load(Path.of(args[0]), options);

        // Use the same fit rows as Main. The inner split indexes the outer training set.
        var outer = Splitter.stratified(data.y(), data.classes(), 0.25, seed);
        var inner = Splitter.stratified(Splitter.labels(data.y(), outer.first()), data.classes(), 0.20, seed + 1);
        int[] fit = Arrays.stream(inner.first()).map(i -> outer.first()[i]).toArray();
        JsonNode baseline = run.required("testAllFeatures");
        if (fit.length != run.required("fit").intValue() || outer.second().length != run.required("test").intValue()
                || inner.second().length != run.required("validation").intValue()
                || data.features() != baseline.required("features").intValue()) {
            throw new IllegalStateException("Dataset split or feature count differs from the recorded run");
        }

        data.encodeText(fit);
        double[][] training = Splitter.rows(data.x(), fit);
        var scaler = new MinMaxScaler().fit(training);
        var balanced = Balancer.balance(scaler.transform(training), Splitter.labels(data.y(), fit),
                data.classes(), Balancer.Config.paper());
        var forest = new SmileForest(trees, seed);
        forest.fit(balanced.x(), balanced.y());
        var predictions = forest.predict(scaler.transform(Splitter.rows(data.x(), outer.second())));
        var metrics = new Metrics(Splitter.labels(data.y(), outer.second()), predictions, data.classes());
        System.out.printf("All %d features, %d test records, accuracy %.6f%n",
                data.features(), outer.second().length, metrics.accuracy());
        // Results writes six decimal places.
        if (Math.abs(metrics.accuracy() - baseline.required("accuracy").doubleValue()) > 0.0000005) {
            throw new IllegalStateException("Baseline accuracy differs from the recorded run");
        }

        var info = new LinkedHashMap<String, String>();
        info.put("trained", LocalDateTime.now().withNano(0).toString());
        info.put("data", run.required("data").asText());
        info.put("model", "smile, " + trees + " trees, seed " + seed);
        info.put("testAccuracy", Double.toString(metrics.accuracy()));
        int[] columns = IntStream.range(0, data.features()).toArray();
        var model = new IdsModel(data.schema(), scaler, columns, forest, data.classNames(), info);
        Path parent = output.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, "baseline-", ".tmp");
        try {
            model.save(temporary);
            Files.move(temporary, output);
        } finally {
            Files.deleteIfExists(temporary);
        }
        System.out.println("Saved all-features model to " + output);
    }
}
