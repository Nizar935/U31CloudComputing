package ids.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ids.eval.Metrics;
import ids.model.IdsModel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Recreate the recorded seed-42 test indices without fitting either model. */
public final class HeldOutReplay {
    private record Row(String source, String raw, int label) {}
    public static final int LIMIT = 128_089;

    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("Expected data folder, model project and output folder");
        Path data = Path.of(args[0]), project = Path.of(args[1]), out = Path.of(args[2]);
        var json = new ObjectMapper();
        var run = json.readTree(project.resolve("results/seed42.json").toFile());
        List<String> classes = json.convertValue(run.required("classes"), json.getTypeFactory()
                .constructCollectionType(List.class, String.class));
        var columns = UnswLoader.columns(data.resolve("NUSW-NB15_features.csv"));
        if (columns.indexOf("attack_cat") != 47 || columns.indexOf("Label") != 48) {
            throw new IOException("Expected the raw UNSW-NB15 schema");
        }
        var files = UnswLoader.dataFiles(data);
        if (files.size() != 4 || run.required("seed").asLong() != 42) throw new IOException("Check seed and raw files");
        var sample = sampledRows(files, classes, run);
        int[] labels = sample.stream().mapToInt(Row::label).toArray();
        var split = Splitter.stratified(labels, classes.size(), 0.25, 42);
        if (split.second().length != LIMIT || sample.size() != run.required("records").asInt() || split.second().length != run.required("test").asInt()
                || split.first().length != run.required("fit").asInt() + run.required("validation").asInt()) {
            throw new IOException("Split differs from seed42.json");
        }

        // Splitter groups the test indices by class. Shuffle only those indices before taking a prefix.
        List<Row> test = new ArrayList<>();
        for (int index : split.second()) test.add(sample.get(index));
        Collections.shuffle(test, new Random(42));
        System.out.printf("Sample %d, training and validation %d, held out %d%n",
                sample.size(), split.first().length, test.size());
        var all = verify(project.resolve("models/ids-model-all.bin"), run.required("testAllFeatures"), test, columns, classes);
        var selected = verify(project.resolve("models/ids-model.bin"), run.required("testSelectedFeatures"), test, columns, classes);
        Files.createDirectories(out);
        try (var traffic = Files.newBufferedWriter(out.resolve("heldout-42.csv"));
             var answers = Files.newBufferedWriter(out.resolve("labels.csv"));
             var evidence = Files.newBufferedWriter(out.resolve("heldout-reference.csv"))) {
            evidence.write("recordId,source,actual,allFeatures,selectedFeatures\n");
            for (int i = 0; i < test.size(); i++) {
                Row row = test.get(i);
                String id = "heldout-42.csv:" + (i + 1);
                String actual = classes.get(row.label());
                traffic.write(features(row.raw()) + "\n");
                answers.write(id + "," + actual + "\n");
                evidence.write(id + "," + row.source() + "," + actual + "," + classes.get(all[i])
                        + "," + classes.get(selected[i]) + "\n");
            }
        }
    }

    static String features(String row) throws IOException {
        int end = row.lastIndexOf(',', row.lastIndexOf(',') - 1);
        if (end < 0 || row.chars().filter(c -> c == ',').count() != 48) {
            throw new IOException("Expected 47 input fields and two labels");
        }
        return row.substring(0, end);
    }

    private static List<Row> sampledRows(List<Path> files, List<String> classes, JsonNode run) throws IOException {
        int[] counts = new int[classes.size()];
        for (Path file : files) {
            try (var reader = Files.newBufferedReader(file)) {
                for (String line; (line = reader.readLine()) != null; ) {
                    if (!line.isBlank()) counts[label(line, classes)]++;
                }
            }
        }
        var random = new Random(run.required("seed").asLong());
        BitSet[] keep = new BitSet[counts.length];
        for (int c = 0; c < counts.length; c++) {
            int target = (int) Math.min(counts[c], Math.max(Math.round(counts[c] * run.required("sample").asDouble()),
                    run.required("minclass").asInt()));
            keep[c] = UnswLoader.choose(counts[c], target, random);
        }
        var rows = new ArrayList<Row>();
        int[] seen = new int[counts.length];
        for (Path file : files) {
            try (var reader = Files.newBufferedReader(file)) {
                int number = 0;
                for (String line; (line = reader.readLine()) != null; ) {
                    number++;
                    if (line.isBlank()) continue;
                    int c = label(line, classes);
                    if (keep[c].get(seen[c]++)) {
                        rows.add(new Row(file.getFileName() + ":" + number, line.replace("\uFEFF", ""), c));
                    }
                }
            }
        }
        return rows;
    }

    private static int label(String line, List<String> classes) throws IOException {
        int end = line.lastIndexOf(','), start = line.lastIndexOf(',', end - 1);
        if (start < 0) throw new IOException("Missing raw columns. Check Git LFS.");
        int index = classes.indexOf(UnswLoader.cleanLabel(line.substring(start + 1, end), false));
        if (index < 0) throw new IOException("Unexpected attack category");
        return index;
    }

    private static int[] verify(Path path, JsonNode expected, List<Row> test, UnswLoader.Columns columns,
                                List<String> classes) throws IOException {
        var model = IdsModel.load(path);
        if (!model.classNames().equals(classes) || model.usedColumns().size() != expected.required("features").asInt()) {
            throw new IOException("Model differs from the recorded experiment");
        }
        int[] predictions = new int[test.size()];
        for (int start = 0; start < test.size(); start += 1024) {
            var inputs = new ArrayList<Map<String, String>>();
            for (Row row : test.subList(start, Math.min(start + 1024, test.size()))) {
                var record = UnswLoader.record(columns, row.raw());
                record.remove("attack_cat");
                record.remove("Label");
                inputs.add(record);
            }
            int i = start;
            for (String answer : model.predictAll(inputs)) predictions[i++] = classes.indexOf(answer);
        }
        var metrics = new Metrics(test.stream().mapToInt(Row::label).toArray(), predictions, classes.size());
        var scores = Map.of("accuracy", metrics.accuracy(), "weightedPrecision", metrics.weightedPrecision(),
                "weightedRecall", metrics.weightedRecall(), "weightedF1", metrics.weightedF1(),
                "macroFalseAlarmRate", metrics.macroFar());
        System.out.println(path.getFileName() + " " + scores);
        for (var entry : scores.entrySet()) {
            if (Math.abs(entry.getValue() - expected.required(entry.getKey()).asDouble()) > 0.0000005) {
                throw new IOException("Held-out " + entry.getKey() + " differs from seed42.json");
            }
        }
        return predictions;
    }
}
