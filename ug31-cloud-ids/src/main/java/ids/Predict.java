package ids;

import ids.data.UnswLoader;
import ids.model.IdsModel;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Classify traffic records with a saved model (made by Main with save=...). Useful for the demo and as an example
 * of how the backend calls the model.
 *
 *   model=models/ids-model.bin
 *   unsw=data/UNSW-NB15_4.csv     a raw UNSW-NB15 file (column names from NUSW-NB15_features.csv next to it)
 *   csv=records.csv               or a CSV with a header row of raw column names
 *   limit=1000                    how many records to classify (default 1000)
 *   out=results/predictions.csv   optional: write one line per record
 *
 * If the records carry the true attack_cat, the real class is printed alongside so you can check the model.
 * Note: records from the raw files were probably also in the training sample, so this is a demo, not an evaluation.
 */
public final class Predict {
    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (String s : args) { int i = s.indexOf('='); if (i > 0) a.put(s.substring(0, i).trim(), s.substring(i + 1).trim()); }
        IdsModel model = IdsModel.load(Path.of(a.getOrDefault("model", "models/ids-model.bin")));
        int limit = Integer.parseInt(a.getOrDefault("limit", "1000"));
        System.out.println("Model: " + model.info());
        System.out.println("Uses " + model.usedColumns().size() + " columns: " + String.join(" ", model.usedColumns()));

        List<Map<String, String>> records = new ArrayList<>();
        if (a.containsKey("unsw")) {
            Path file = Path.of(a.get("unsw"));
            Path features = file.toAbsolutePath().getParent().resolve("NUSW-NB15_features.csv");
            UnswLoader.Columns cols = UnswLoader.columns(features);
            try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                while ((line = r.readLine()) != null && records.size() < limit) if (!line.isBlank()) records.add(UnswLoader.record(cols, line));
            }
        } else if (a.containsKey("csv")) {
            try (BufferedReader r = Files.newBufferedReader(Path.of(a.get("csv")), StandardCharsets.UTF_8)) {
                String[] header = r.readLine().replace("\uFEFF", "").split(",", -1);
                for (int i = 0; i < header.length; i++) header[i] = UnswLoader.cleanName(header[i]);
                String line;
                while ((line = r.readLine()) != null && records.size() < limit) {
                    if (line.isBlank()) continue;
                    String[] p = line.split(",", -1);
                    Map<String, String> m = new LinkedHashMap<>();
                    for (int i = 0; i < header.length && i < p.length; i++) m.put(header[i], p[i]);
                    records.add(m);
                }
            }
        } else {
            System.err.println("Give unsw=FILE or csv=FILE");
            System.exit(1);
        }

        long t0 = System.nanoTime();
        List<String> pred = model.predictAll(records);
        double ms = (System.nanoTime() - t0) / 1e6;

        Map<String, Integer> byClass = new TreeMap<>();
        int known = 0, correct = 0;
        PrintWriter out = a.containsKey("out") ? openOut(Path.of(a.get("out"))) : null;
        if (out != null) out.println("record,predicted,actual");
        for (int i = 0; i < pred.size(); i++) {
            byClass.merge(pred.get(i), 1, Integer::sum);
            String actual = records.get(i).containsKey("attack_cat") ? UnswLoader.cleanLabel(records.get(i).get("attack_cat"), false) : "";
            if (!actual.isEmpty()) { known++; if (actual.equals(pred.get(i))) correct++; }
            if (out != null) out.println(i + "," + pred.get(i) + "," + actual);
        }
        if (out != null) out.close();

        System.out.printf("Classified %d records in %.1f ms (%.3f ms per record)%n", pred.size(), ms, ms / Math.max(1, pred.size()));
        System.out.println("Predicted classes: " + byClass);
        if (known > 0) System.out.printf("Agreement with the true attack_cat: %d of %d (%.2f%%)%n", correct, known, 100.0 * correct / known);
        if (out != null) System.out.println("Wrote " + Path.of(a.get("out")).toAbsolutePath());
    }

    private static PrintWriter openOut(Path p) throws java.io.IOException {
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        return new PrintWriter(Files.newBufferedWriter(p, StandardCharsets.UTF_8));
    }
}
