package ids.data;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Simple CSV loader (no quoted commas). Text columns are label-encoded (index of first appearance).
 * For UNSW-NB15 multi-class use: label="attack_cat", drop={"id","label"}.
 */
public final class CsvLoader {
    private CsvLoader() {}

    public static Dataset load(Path file, String labelColumn, Set<String> drop) throws IOException {
        List<String> lines = Files.readAllLines(file);
        String[] header = lines.get(0).split(",", -1);
        for (int i = 0; i < header.length; i++) header[i] = header[i].trim();
        int labelIdx = labelColumn.equals("last") ? header.length - 1 : Arrays.asList(header).indexOf(labelColumn);
        if (labelIdx < 0) throw new IllegalArgumentException("Label column not found: " + labelColumn);

        List<Integer> featCols = new ArrayList<>();
        for (int i = 0; i < header.length; i++)
            if (i != labelIdx && !drop.contains(header[i])) featCols.add(i);

        int n = lines.size() - 1, d = featCols.size();
        String[][] raw = new String[n][];
        for (int r = 0; r < n; r++) raw[r] = lines.get(r + 1).split(",", -1);

        // a column is numeric if every non-empty value parses as a number
        boolean[] numeric = new boolean[d];
        for (int c = 0; c < d; c++) {
            numeric[c] = true;
            for (int r = 0; r < n && numeric[c]; r++) {
                String v = raw[r][featCols.get(c)].trim();
                if (!v.isEmpty()) {
                    try { Double.parseDouble(v); } catch (NumberFormatException e) { numeric[c] = false; }
                }
            }
        }
        List<Map<String, Integer>> codes = new ArrayList<>();
        for (int c = 0; c < d; c++) codes.add(new LinkedHashMap<>());

        double[][] x = new double[n][d];
        for (int r = 0; r < n; r++)
            for (int c = 0; c < d; c++) {
                String v = raw[r][featCols.get(c)].trim();
                if (numeric[c]) x[r][c] = v.isEmpty() ? 0 : Double.parseDouble(v);
                else {
                    Map<String, Integer> m = codes.get(c);
                    Integer code = m.get(v);
                    if (code == null) { code = m.size(); m.put(v, code); }
                    x[r][c] = code;
                }
            }

        Map<String, Integer> classIdx = new LinkedHashMap<>();
        int[] y = new int[n];
        for (int r = 0; r < n; r++) {
            String lab = raw[r][labelIdx].trim();
            Integer code = classIdx.get(lab);
            if (code == null) { code = classIdx.size(); classIdx.put(lab, code); }
            y[r] = code;
        }
        String[] names = new String[d];
        for (int c = 0; c < d; c++) names[c] = header[featCols.get(c)];
        return new Dataset(x, y, names, classIdx.keySet().toArray(new String[0]));
    }
}
