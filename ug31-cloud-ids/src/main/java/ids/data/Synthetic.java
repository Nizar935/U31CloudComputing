package ids.data;

import java.util.Random;

/** Small imbalanced demo dataset so the pipeline can be tried without the real CSV. First 8 features are informative, the rest are noise. */
public final class Synthetic {
    private Synthetic() {}

    public static Dataset make(int n, long seed) {
        Random rnd = new Random(seed);
        int d = 30, informative = 8;
        double[] cum = {0.80, 0.90, 0.97, 1.00}; // normal 80%, then three attack types (10%, 7%, 3%)
        double[][] x = new double[n][d];
        int[] y = new int[n];
        for (int i = 0; i < n; i++) {
            double u = rnd.nextDouble();
            int c = 0;
            while (u > cum[c]) c++;
            y[i] = c;
            for (int f = 0; f < d; f++) {
                double mean = (c > 0 && f < informative && f % 4 == c) ? 3.0 : 0.0;
                x[i][f] = mean + rnd.nextGaussian();
            }
        }
        String[] names = new String[d];
        for (int f = 0; f < d; f++) names[f] = (f < informative ? "info_" : "noise_") + f;
        return new Dataset(x, y, names, new String[]{"normal", "attack_a", "attack_b", "attack_c"}, Schema.numeric(names), null);
    }
}
