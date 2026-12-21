package ids.model;

import ids.data.MinMaxScaler;
import ids.data.Schema;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * A trained detector, ready to classify new traffic records. This is what the backend (Member 3) and the cloud
 * workers (Member 2) load. It bundles everything needed to repeat the training-time preprocessing exactly:
 * text-to-number encoding (Schema) -> min-max scaling (fitted on training data) -> the selected feature columns
 * -> the random forest.
 *
 * <pre>
 *   IdsModel m = IdsModel.load(Path.of("models/ids-model.bin"));
 *   String verdict = m.predict(Map.of("proto", "tcp", "service", "http", "sbytes", "1024", ...));
 * </pre>
 * Keys are the raw column names from {@link #inputColumns()}; values are the raw text as in the CSV.
 * Missing keys count as blank. Unknown text values (e.g. a protocol never seen in training) are allowed.
 */
public final class IdsModel implements Serializable {
    private static final long serialVersionUID = 1L;

    private final Schema schema;
    private final MinMaxScaler scaler;
    private final int[] columns;
    private final Classifier classifier;
    private final String[] classNames;
    private final LinkedHashMap<String, String> info;

    public IdsModel(Schema schema, MinMaxScaler scaler, int[] columns, Classifier classifier, String[] classNames,
                    Map<String, String> info) {
        this.schema = schema; this.scaler = scaler; this.columns = columns.clone(); this.classifier = classifier;
        this.classNames = classNames.clone(); this.info = new LinkedHashMap<>(info);
    }

    /** The raw columns a record may contain (the model reads only the selected ones, see {@link #usedColumns()}). */
    public List<String> inputColumns() { return List.of(schema.names()); }
    /** The columns the model actually uses: the GOA-GA selection. */
    public List<String> usedColumns() {
        String[] n = schema.names();
        List<String> out = new ArrayList<>();
        for (int c : columns) out.add(n[c]);
        return out;
    }
    public List<String> classNames() { return List.of(classNames); }
    /** Training details: dataset, seed, trees, date, test accuracy etc. */
    public Map<String, String> info() { return Collections.unmodifiableMap(info); }

    /** Classify one record. Returns a class name such as "Normal", "Exploits" or "DoS". */
    public String predict(Map<String, String> record) { return predictAll(List.of(record)).get(0); }

    /** Classify many records at once (much faster than one at a time). */
    public List<String> predictAll(List<Map<String, String>> records) {
        double[][] x = new double[records.size()][];
        for (int i = 0; i < x.length; i++) {
            double[] scaled = scaler.transform(schema.encode(records.get(i)));
            double[] row = new double[columns.length];
            for (int j = 0; j < columns.length; j++) row[j] = scaled[columns[j]];
            x[i] = row;
        }
        int[] p = classifier.predict(x);
        List<String> out = new ArrayList<>(p.length);
        for (int v : p) out.add(classNames[v]);
        return out;
    }

    /** True if the class name is anything other than normal traffic. */
    public static boolean isAttack(String className) { return !className.equalsIgnoreCase("Normal"); }

    public void save(Path file) throws IOException {
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        try (ObjectOutputStream out = new ObjectOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeObject(this);
        }
    }

    /** Only load model files you produced yourself: Java deserialization of untrusted files is unsafe. */
    public static IdsModel load(Path file) throws IOException {
        try (ObjectInputStream in = new ObjectInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            return (IdsModel) in.readObject();
        } catch (ClassNotFoundException e) {
            throw new IOException("Model file needs classes that are not on the classpath (is Smile included?)", e);
        }
    }
}
