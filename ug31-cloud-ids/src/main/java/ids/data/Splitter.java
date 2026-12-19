package ids.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Stratified splitting: every class keeps (about) its original proportion in both parts. */
public final class Splitter {
    private Splitter() {}

    public record Split(int[] first, int[] second) {}

    /** {@code second} receives about {@code fraction} of each class. Classes with 1 record stay in {@code first}. */
    public static Split stratified(int[] y, int nClasses, double fraction, long seed) {
        Random rnd = new Random(seed);
        List<List<Integer>> byClass = new ArrayList<>();
        for (int c = 0; c < nClasses; c++) byClass.add(new ArrayList<>());
        for (int i = 0; i < y.length; i++) byClass.get(y[i]).add(i);

        List<Integer> a = new ArrayList<>(), b = new ArrayList<>();
        for (List<Integer> idx : byClass) {
            Collections.shuffle(idx, rnd);
            int n = idx.size();
            int nb = n >= 2 ? Math.max(1, Math.min(n - 1, (int) Math.round(n * fraction))) : 0;
            for (int k = 0; k < n; k++) (k < nb ? b : a).add(idx.get(k));
        }
        return new Split(toArray(a), toArray(b));
    }

    public static double[][] rows(double[][] x, int[] idx) {
        double[][] out = new double[idx.length][];
        for (int i = 0; i < idx.length; i++) out[i] = x[idx[i]];
        return out;
    }

    public static int[] labels(int[] y, int[] idx) {
        int[] out = new int[idx.length];
        for (int i = 0; i < idx.length; i++) out[i] = y[idx[i]];
        return out;
    }

    private static int[] toArray(List<Integer> l) {
        int[] r = new int[l.size()];
        for (int i = 0; i < r.length; i++) r[i] = l.get(i);
        return r;
    }
}
