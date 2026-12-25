package ids.data;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * Loads the four RAW UNSW-NB15 files (UNSW-NB15_1.csv ... UNSW-NB15_4.csv, about 2.54 million records).
 *
 * These files have no header row: the 49 column names and types come from NUSW-NB15_features.csv in the same folder.
 * Clean-up applied:
 *  - attack_cat is blank for normal traffic -> "Normal"; stray spaces are trimmed; "Backdoors" is merged into "Backdoor".
 *  - blank, "-" and hex values (ports such as 0xcc09) in numeric columns are handled by {@link Schema#parseNumeric}.
 *  - the byte-order mark at the start of each file is removed.
 *  - column names lose stray spaces ("ct_src_ ltm" -> "ct_src_ltm").
 * Text columns (proto, state, service) are returned as text; they are numbered later, from the training rows only
 * (see {@link Dataset#encodeText}).
 *
 * Sampling (the full data needs several GB of memory and makes GOA-GA far too slow on a laptop):
 * each class keeps exactly max(count * sample, minPerClass) records (chosen at random), or all of them if it has
 * fewer. sample=1 keeps everything. Class 0 is always Normal; attack classes follow from biggest to smallest.
 * The data is read twice (count, then keep), so memory holds only the kept records.
 */
public final class UnswLoader {
    private UnswLoader() {}

    public static final String NORMAL = "Normal";

    /** @param sample fraction of each class to keep (0..1]; @param minPerClass keep at least this many per class. */
    public record Options(String label, Set<String> drop, double sample, int minPerClass, long seed) {}

    /** Column names and whether each is nominal, read from NUSW-NB15_features.csv. */
    public record Columns(String[] names, boolean[] nominal) {
        public int indexOf(String name) {
            for (int i = 0; i < names.length; i++) if (names[i].equalsIgnoreCase(name)) return i;
            return -1;
        }
    }

    public static Columns columns(Path featuresCsv) throws IOException {
        List<String> lines = Files.readAllLines(featuresCsv, StandardCharsets.ISO_8859_1);
        List<String> names = new ArrayList<>();
        List<Boolean> nominal = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            String[] p = lines.get(i).split(",", 4); // No.,Name,Type,Description (description may contain commas)
            names.add(cleanName(p[1]));
            nominal.add(p[2].trim().equalsIgnoreCase("nominal"));
        }
        boolean[] nom = new boolean[nominal.size()];
        for (int i = 0; i < nom.length; i++) nom[i] = nominal.get(i);
        return new Columns(names.toArray(new String[0]), nom);
    }

    /** The UNSW-NB15_N.csv files in a folder, in numeric order. */
    public static List<Path> dataFiles(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            List<Path> files = new ArrayList<>(s.filter(p -> p.getFileName().toString().matches("UNSW-NB15_\\d+\\.csv")).toList());
            files.sort(Comparator.comparing(p -> p.getFileName().toString()));
            if (files.isEmpty()) throw new IOException("No UNSW-NB15_N.csv files in " + dir.toAbsolutePath());
            return files;
        }
    }

    public static String cleanName(String raw) { return raw.replace("\uFEFF", "").replace(" ", "").trim(); }

    /** attack_cat clean-up; for the binary Label column, 0 -> Normal and 1 -> Attack. */
    public static String cleanLabel(String raw, boolean binary) {
        String v = raw.trim();
        if (binary) return v.equals("0") ? NORMAL : "Attack";
        if (v.isEmpty()) return NORMAL;
        if (v.equalsIgnoreCase("Backdoors")) return "Backdoor";
        return v;
    }

    public static Dataset load(Path dir, Options o) throws IOException {
        Columns cols = columns(dir.resolve("NUSW-NB15_features.csv"));
        List<Path> files = dataFiles(dir);
        int labelIdx = cols.indexOf(o.label());
        if (labelIdx < 0) throw new IllegalArgumentException("Label column not found: " + o.label() + " (try attack_cat or Label)");
        boolean binary = cols.names()[labelIdx].equalsIgnoreCase("Label");

        // never keep the other label column as a feature: it would give the answer away
        Set<String> drop = new HashSet<>();
        for (String s : o.drop()) if (!s.isBlank()) drop.add(cleanName(s).toLowerCase());
        drop.add(binary ? "attack_cat" : "label");
        List<Integer> featCols = new ArrayList<>();
        for (int i = 0; i < cols.names().length; i++)
            if (i != labelIdx && !drop.contains(cols.names()[i].toLowerCase())) featCols.add(i);

        // pass 1: count each class
        Map<String, Long> counts = new HashMap<>();
        long total = 0;
        for (Path f : files)
            try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.isBlank()) continue;
                    String[] p = line.split(",", -1);
                    counts.merge(cleanLabel(p[labelIdx], binary), 1L, Long::sum);
                    total++;
                }
            }
        List<String> classes = new ArrayList<>(counts.keySet());
        // Normal first (class 0), then the attack classes from biggest to smallest
        classes.sort(Comparator.comparing((String c) -> !c.equals(NORMAL)).thenComparing(c -> -counts.get(c)).thenComparing(c -> c));
        Map<String, Integer> classIdx = new HashMap<>();
        Random rnd = new Random(o.seed());
        BitSet[] keep = new BitSet[classes.size()];
        for (int c = 0; c < classes.size(); c++) {
            classIdx.put(classes.get(c), c);
            int n = Math.toIntExact(counts.get(classes.get(c)));
            int target = (int) Math.min(n, Math.max(Math.round(n * o.sample()), o.minPerClass()));
            keep[c] = choose(n, target, rnd);
        }

        // pass 2: keep the sampled records
        String[] names = new String[featCols.size()];
        boolean[] nominal = new boolean[featCols.size()];
        for (int j = 0; j < names.length; j++) { names[j] = cols.names()[featCols.get(j)]; nominal[j] = cols.nominal()[featCols.get(j)]; }
        Schema schema = new Schema(names, nominal);
        Map<String, String> pool = new HashMap<>(); // one shared String per distinct value, to save memory
        List<double[]> xs = new ArrayList<>();
        List<String[]> txt = new ArrayList<>();
        List<Integer> ys = new ArrayList<>();
        long[] kept = new long[classes.size()];
        int[] seen = new int[classes.size()];
        for (Path f : files)
            try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                String line;
                boolean first = true;
                while ((line = r.readLine()) != null) {
                    if (first) { line = line.replace("\uFEFF", ""); first = false; }
                    if (line.isBlank()) continue;
                    String[] p = line.split(",", -1);
                    int c = classIdx.get(cleanLabel(p[labelIdx], binary));
                    if (!keep[c].get(seen[c]++)) continue;
                    double[] row = new double[featCols.size()];
                    String[] t = new String[featCols.size()];
                    for (int j = 0; j < row.length; j++) {
                        String v = p[featCols.get(j)];
                        if (nominal[j]) { t[j] = pool.computeIfAbsent(v.trim(), z -> z); row[j] = Double.NaN; }
                        else row[j] = Schema.parseNumeric(v);
                    }
                    xs.add(row);
                    txt.add(t);
                    ys.add(c);
                    kept[c]++;
                }
            }

        System.out.printf("UNSW-NB15: %d records in %d files; kept %d (sample=%s, minclass=%d)%n",
                total, files.size(), xs.size(), o.sample(), o.minPerClass());
        for (int c = 0; c < classes.size(); c++)
            System.out.printf("  %-15s %9d -> %7d%n", classes.get(c), counts.get(classes.get(c)), kept[c]);

        int[] y = new int[ys.size()];
        for (int i = 0; i < y.length; i++) y[i] = ys.get(i);
        return new Dataset(xs.toArray(new double[0][]), y, names, classes.toArray(new String[0]), schema, byColumn(txt, nominal));
    }

    /** Rows of text -> text[col][row], with null for numeric columns. */
    static String[][] byColumn(List<String[]> rows, boolean[] nominal) {
        String[][] out = new String[nominal.length][];
        for (int c = 0; c < nominal.length; c++) {
            if (!nominal[c]) continue;
            out[c] = new String[rows.size()];
            for (int r = 0; r < rows.size(); r++) out[c][r] = rows.get(r)[c];
        }
        return out;
    }

    /** Exactly {@code k} of the positions 0..n-1, chosen at random (Floyd's algorithm). */
    static BitSet choose(int n, int k, Random rnd) {
        BitSet b = new BitSet(n);
        if (k >= n) { b.set(0, n); return b; }
        for (int j = n - k; j < n; j++) {
            int t = rnd.nextInt(j + 1);
            if (b.get(t)) b.set(j); else b.set(t);
        }
        return b;
    }

    /** Turn one raw line into column name -> text, e.g. to send a record to a saved model. */
    public static Map<String, String> record(Columns cols, String line) {
        String[] p = line.replace("\uFEFF", "").split(",", -1);
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < cols.names().length && i < p.length; i++) m.put(cols.names()[i], p[i]);
        return m;
    }
}
