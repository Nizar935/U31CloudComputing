package ids.data;

import java.io.Serializable;
import java.util.*;

/**
 * How raw text values become numbers, for each input column. Saved inside the trained model so that new
 * records (for example from the backend) are encoded exactly as the training data was.
 *  - numeric columns: parsed as numbers; blank or "-" becomes 0; hex such as 0xcc09 is decoded (UNSW-NB15 ports).
 *  - nominal (text) columns: each distinct value gets a code in order of first appearance; unseen values become -1.
 */
public final class Schema implements Serializable {
    private static final long serialVersionUID = 1L;

    private final String[] names;
    private final boolean[] nominal;
    private final ArrayList<LinkedHashMap<String, Integer>> codes = new ArrayList<>();

    public Schema(String[] names, boolean[] nominal) {
        this.names = names.clone();
        this.nominal = nominal.clone();
        for (int i = 0; i < names.length; i++) codes.add(new LinkedHashMap<>());
    }

    /** All columns numeric (synthetic data). */
    public static Schema numeric(String[] names) { return new Schema(names, new boolean[names.length]); }

    public String[] names() { return names.clone(); }
    public int size() { return names.length; }
    public boolean isNominal(int col) { return nominal[col]; }
    /** The text values seen during loading for a nominal column, in code order (code 0 first). */
    public List<String> categories(int col) { return new ArrayList<>(codes.get(col).keySet()); }

    /** Encode one value while LOADING data: unseen text values are given a new code. */
    public double learn(int col, String raw) {
        if (!nominal[col]) return parseNumeric(raw);
        LinkedHashMap<String, Integer> m = codes.get(col);
        String v = raw.trim();
        Integer code = m.get(v);
        if (code == null) { code = m.size(); m.put(v, code); }
        return code;
    }

    /** Encode one value for PREDICTION: the codes are fixed, unseen text values become -1. */
    public double value(int col, String raw) {
        if (raw == null) return nominal[col] ? -1 : 0;
        if (!nominal[col]) return parseNumeric(raw);
        return codes.get(col).getOrDefault(raw.trim(), -1);
    }

    /** Encode a record given as column name -> raw text. Missing columns count as blank. */
    public double[] encode(Map<String, String> record) {
        double[] row = new double[names.length];
        for (int i = 0; i < names.length; i++) row[i] = value(i, record.get(names[i]));
        return row;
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
