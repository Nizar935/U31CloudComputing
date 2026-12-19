package ids.balance;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Bakro et al., Algorithm 3 (ADASYN-RUS). Apply to the TRAINING set only, never to validation or test data.
 *  - class with fewer than minorityBelow records  -> ADASYN up to about minorityTarget records
 *  - class with more than majorityAbove records   -> random under-sampling to round(count * majorityKeep)
 *  - otherwise unchanged
 */
public final class Balancer {
    private Balancer() {}

    public record Config(int minorityBelow, int minorityTarget, int majorityAbove, double majorityKeep, int k, long seed) {
        /** The paper's values: 1,000 / 3,000 / 100,000 / 0.8. */
        public static Config paper() { return new Config(1000, 3000, 100_000, 0.8, 5, 42L); }
    }

    public record Balanced(double[][] x, int[] y) {}

    public static Balanced balance(double[][] x, int[] y, int nClasses, Config cfg) {
        Random rnd = new Random(cfg.seed());
        List<double[]> outX = new ArrayList<>();
        List<Integer> outY = new ArrayList<>();
        for (int c = 0; c < nClasses; c++) {
            List<Integer> idx = new ArrayList<>();
            for (int i = 0; i < y.length; i++) if (y[i] == c) idx.add(i);
            int n = idx.size();
            if (n == 0) continue;
            if (n < cfg.minorityBelow()) {
                for (int i : idx) { outX.add(x[i]); outY.add(c); }
                for (double[] s : Adasyn.generate(x, y, c, cfg.minorityTarget(), cfg.k(), cfg.seed() + c)) { outX.add(s); outY.add(c); }
            } else if (n > cfg.majorityAbove()) {
                Collections.shuffle(idx, rnd);
                int keep = (int) Math.round(n * cfg.majorityKeep());
                for (int t = 0; t < keep; t++) { outX.add(x[idx.get(t)]); outY.add(c); }
            } else {
                for (int i : idx) { outX.add(x[i]); outY.add(c); }
            }
        }
        int[] oy = new int[outY.size()];
        for (int i = 0; i < oy.length; i++) oy[i] = outY.get(i);
        return new Balanced(outX.toArray(new double[0][]), oy);
    }
}
