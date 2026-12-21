package ids.eval;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Collects one run's settings and results and writes them as JSON, so runs can be compared, tabulated for the
 * report, and read by the cloud side (e.g. uploaded to S3 by the worker). No JSON library needed.
 */
public final class Results {
    private final Map<String, Object> root = new LinkedHashMap<>();
    private record Raw(String json) {}

    public void put(String key, Object value) { root.put(key, value); }
    public void putList(String key, List<String> values) { root.put(key, new ArrayList<>(values)); }
    /** Insert text that is already valid JSON, e.g. "[1, 2, 3]". */
    public void putRaw(String key, String json) { root.put(key, new Raw(json)); }

    public void putMetrics(String key, int nFeatures, Metrics m, double trainSec, double predictSec, String[] classNames) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("features", nFeatures);
        e.put("accuracy", m.accuracy());
        e.put("weightedPrecision", m.weightedPrecision());
        e.put("weightedRecall", m.weightedRecall());
        e.put("weightedF1", m.weightedF1());
        e.put("macroFalseAlarmRate", m.macroFar());
        e.put("trainSeconds", trainSec);
        e.put("predictSeconds", predictSec);
        Map<String, Object> per = new LinkedHashMap<>();
        for (int c = 0; c < classNames.length; c++) {
            Map<String, Object> pc = new LinkedHashMap<>();
            pc.put("precision", m.precision(c));
            pc.put("recall", m.recall(c));
            pc.put("f1", m.f1(c));
            pc.put("falseAlarmRate", m.far(c));
            per.put(classNames[c], pc);
        }
        e.put("perClass", per);
        root.put(key, e);
    }

    /** Look up a value; "a.b" reads key b inside map a. */
    @SuppressWarnings("unchecked")
    public Object get(String dotted) {
        Object cur = root;
        for (String part : dotted.split("\\.")) {
            if (!(cur instanceof Map)) return null;
            cur = ((Map<String, Object>) cur).get(part);
        }
        return cur;
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder();
        write(sb, root, 0);
        return sb.append('\n').toString();
    }

    public void write(Path file) throws IOException {
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Files.writeString(file, toJson(), StandardCharsets.UTF_8);
    }

    private static void write(StringBuilder sb, Object v, int indent) {
        if (v == null) sb.append("null");
        else if (v instanceof Raw r) sb.append(r.json());
        else if (v instanceof Double d) sb.append(d.isNaN() || d.isInfinite() ? "null" : String.format(Locale.ROOT, "%.6f", d));
        else if (v instanceof Number || v instanceof Boolean) sb.append(v);
        else if (v instanceof Map<?, ?> m) {
            sb.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                sb.append("  ".repeat(indent + 1)).append(quote(String.valueOf(e.getKey()))).append(": ");
                write(sb, e.getValue(), indent + 1);
                sb.append(++i < m.size() ? ",\n" : "\n");
            }
            sb.append("  ".repeat(indent)).append('}');
        } else if (v instanceof Collection<?> c) {
            sb.append('[');
            int i = 0;
            for (Object o : c) { if (i++ > 0) sb.append(", "); write(sb, o, indent); }
            sb.append(']');
        } else sb.append(quote(String.valueOf(v)));
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> { if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch)); else sb.append(ch); }
            }
        }
        return sb.append('"').toString();
    }
}
