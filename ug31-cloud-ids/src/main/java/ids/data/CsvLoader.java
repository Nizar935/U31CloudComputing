package ids.data;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Simple loader for a CSV WITH a header row (no quoted commas), e.g. the official UNSW-NB15 training/testing sets.
 * For the four raw UNSW-NB15 files (no header) use {@link UnswLoader} instead.
 * Text columns are kept as text and numbered later from the training rows only (see Dataset#encodeText).
 * For the official training/testing sets, multi-class: label="attack_cat", drop={"id","label"}.
 */
public final class CsvLoader {
    private CsvLoader() {}

    public static Dataset load(Path file, String labelColumn, Set<String> drop) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        String[] header = lines.get(0).replace("\uFEFF", "").split(",", -1);
        for (int i = 0; i < header.length; i++) header[i] = header[i].trim();
        int labelIdx = labelColumn.equals("last") ? header.length - 1 : Arrays.asList(header).indexOf(labelColumn);
        if (labelIdx < 0) throw new IllegalArgumentException("Label column not found: " + labelColumn);

        List<Integer> featCols = new ArrayList<>();
        for (int i = 0; i < header.length; i++)
            if (i != labelIdx && !drop.contains(header[i])) featCols.add(i);

        List<String[]> raw = new ArrayList<>();
        for (int r = 1; r < lines.size(); r++) if (!lines.get(r).isBlank()) raw.add(lines.get(r).split(",", -1));
        int n = raw.size(), d = featCols.size();

        // a column is numeric if every value parses as a number (blank, "-" and hex count as numeric)
        boolean[] nominal = new boolean[d];
        String[] names = new String[d];
        for (int c = 0; c < d; c++) {
            names[c] = header[featCols.get(c)];
            for (int r = 0; r < n && !nominal[c]; r++) if (!Schema.looksNumeric(raw.get(r)[featCols.get(c)])) nominal[c] = true;
        }
        Schema schema = new Schema(names, nominal);

        // numbers now; text columns kept as text and numbered later from the training rows only
        double[][] x = new double[n][d];
        String[][] text = new String[d][];
        for (int c = 0; c < d; c++) if (nominal[c]) text[c] = new String[n];
        for (int r = 0; r < n; r++)
            for (int c = 0; c < d; c++) {
                String v = raw.get(r)[featCols.get(c)];
                if (nominal[c]) { text[c][r] = v.trim(); x[r][c] = Double.NaN; }
                else x[r][c] = Schema.parseNumeric(v);
            }

        Map<String, Integer> classIdx = new LinkedHashMap<>();
        int[] y = new int[n];
        for (int r = 0; r < n; r++) {
            String lab = raw.get(r)[labelIdx].trim();
            Integer code = classIdx.get(lab);
            if (code == null) { code = classIdx.size(); classIdx.put(lab, code); }
            y[r] = code;
        }
        return new Dataset(x, y, names, classIdx.keySet().toArray(new String[0]), schema, text);
    }
}
