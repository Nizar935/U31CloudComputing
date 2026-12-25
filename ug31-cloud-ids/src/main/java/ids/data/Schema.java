package ids.data;

import java.io.Serializable;
import java.util.*;

/**
 * How raw text values become numbers, for each input column. Saved inside the trained model so that new
 * records (for example from the backend) are encoded exactly as the training data was.
 *  - numeric columns: parsed as numbers; blank or "-" becomes 0; hex such as 0xcc09 is decoded (UNSW-NB15 ports).
 *  - nominal (text) columns such as proto, state and service: the numbering is LEARNED FROM THE TRAINING ROWS ONLY,
 *    after the train/test split ({@link #fit}). Values are numbered in alphabetical order; a value that never
 *    appears in the training rows (e.g. only in the test set, or in live traffic) becomes -1.
 */
public final class Schema implements Serializable {
    private static final long serialVersionUID = 2L;

    private final String[] names;
    private final boolean[] nominal;
    private final ArrayList<HashMap<String, Integer>> codes = new ArrayList<>();
    private boolean fitted;

    public Schema(String[] names, boolean[] nominal) {
        this.names = names.clone();
        this.nominal = nominal.clone();
        for (int i = 0; i < names.length; i++) codes.add(new HashMap<>());
        fitted = !anyNominal();
    }

    /** All columns numeric (synthetic data): nothing to fit. */
    public static Schema numeric(String[] names) { return new Schema(names, new boolean[names.length]); }

    public String[] names() { return names.clone(); }
    public int size() { return names.length; }
    public boolean isNominal(int col) { return nominal[col]; }
    public boolean isFitted() { return fitted; }
    private boolean anyNominal() { for (boolean b : nominal) if (b) return true; return false; }

    /** The text values learned for a nominal column, in code order (code 0 first). */
    public List<String> categories(int col) {
        String[] out = new String[codes.get(col).size()];
        for (Map.Entry<String, Integer> e : codes.get(col).entrySet()) out[e.getValue()] = e.getKey();
        return List.of(out);
    }

    /**
     * Learn the numbering of every nominal column from the given rows only (the training rows).
     * @param text  text[col][row] for nominal columns (null for numeric columns), as kept by the loaders
     * @param rows  the row indices to learn from
     */
    public void fit(String[][] text, int[] rows) {
        for (int c = 0; c < names.length; c++) {
            if (!nominal[c]) continue;
            TreeSet<String> seen = new TreeSet<>();
            for (int r : rows) seen.add(text[c][r].trim());
            HashMap<String, Integer> m = codes.get(c);
            m.clear();
            for (String v : seen) m.put(v, m.size());
        }
        fitted = true;
    }

    /** Fill the nominal columns of x (all rows) using the learned numbering. Unseen values become -1. */
    public void encodeInto(double[][] x, String[][] text) {
        requireFitted();
        for (int c = 0; c < names.length; c++) {
            if (!nominal[c]) continue;
            for (int r = 0; r < x.length; r++) x[r][c] = value(c, text[c][r]);
        }
    }

    /** Encode one value for PREDICTION. Numeric columns are parsed; nominal values not seen in training become -1. */
    public double value(int col, String raw) {
        if (raw == null) return nominal[col] ? -1 : 0;
        if (!nominal[col]) return parseNumeric(raw);
        requireFitted();
        return codes.get(col).getOrDefault(raw.trim(), -1);
    }

    /** Encode a record given as column name -> raw text. Missing columns count as blank. */
    public double[] encode(Map<String, String> record) {
        double[] row = new double[names.length];
        for (int i = 0; i < names.length; i++) row[i] = value(i, record.get(names[i]));
        return row;
    }

    private void requireFitted() {
        if (!fitted) throw new IllegalStateException("Schema.fit(...) must be called on the training rows first");
    }

    /** Number parsing used for every numeric column. */
    public static double parseNumeric(String raw) {
        String v = raw.trim();
        if (v.isEmpty() || v.equals("-")) return 0;
        if (v.startsWith("0x") || v.startsWith("0X")) return Long.parseLong(v.substring(2), 16);
        return Double.parseDouble(v);
    }

    /** True if the value would parse as a number (blank and "-" count as numeric). */
    public static boolean looksNumeric(String raw) {
        try { parseNumeric(raw); return true; } catch (NumberFormatException e) { return false; }
    }
}
