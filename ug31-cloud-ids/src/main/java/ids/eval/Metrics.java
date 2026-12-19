package ids.eval;

/** Confusion-matrix metrics for multi-class IDS evaluation (one-vs-rest per class, weighted by class support). */
public final class Metrics {
    private final long[][] cm; // cm[actual][predicted]
    private final int k;
    private final long total;

    public Metrics(int[] actual, int[] predicted, int nClasses) {
        k = nClasses;
        cm = new long[k][k];
        for (int i = 0; i < actual.length; i++) cm[actual[i]][predicted[i]]++;
        total = actual.length;
    }

    private long tp(int c) { return cm[c][c]; }
    private long support(int c) { long s = 0; for (int j = 0; j < k; j++) s += cm[c][j]; return s; }
    private long predicted(int c) { long s = 0; for (int i = 0; i < k; i++) s += cm[i][c]; return s; }
    private static double div(double a, double b) { return b == 0 ? 0 : a / b; }

    public double accuracy() { long t = 0; for (int c = 0; c < k; c++) t += tp(c); return div(t, total); }
    public double precision(int c) { return div(tp(c), predicted(c)); }
    public double recall(int c) { return div(tp(c), support(c)); }
    public double f1(int c) { double p = precision(c), r = recall(c); return div(2 * p * r, p + r); }
    /** False alarm rate FP/(FP+TN), class c versus everything else. */
    public double far(int c) { long fp = predicted(c) - tp(c); long tn = total - support(c) - predicted(c) + tp(c); return div(fp, fp + tn); }

    private double weighted(java.util.function.IntToDoubleFunction f) {
        double s = 0;
        for (int c = 0; c < k; c++) s += f.applyAsDouble(c) * support(c);
        return div(s, total);
    }
    public double weightedPrecision() { return weighted(this::precision); }
    public double weightedRecall() { return weighted(this::recall); }
    public double weightedF1() { return weighted(this::f1); }
    /** Average FAR over classes that occur in the data. */
    public double macroFar() {
        double s = 0; int n = 0;
        for (int c = 0; c < k; c++) if (support(c) > 0) { s += far(c); n++; }
        return div(s, n);
    }

    public String perClassReport(String[] names) {
        StringBuilder sb = new StringBuilder(String.format("%-14s %8s %8s %8s %8s %8s%n", "class", "support", "prec", "recall", "F1", "FAR"));
        for (int c = 0; c < k; c++)
            sb.append(String.format("%-14s %8d %8.4f %8.4f %8.4f %8.4f%n", names[c], support(c), precision(c), recall(c), f1(c), far(c)));
        return sb.toString();
    }
}
