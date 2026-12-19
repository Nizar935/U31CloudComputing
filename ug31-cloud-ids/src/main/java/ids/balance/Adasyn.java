package ids.balance;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

/**
 * ADASYN (He et al., 2008) for ONE class, grown to a target class size.
 * More synthetic samples are made around minority records that have many other-class neighbours (the hard ones).
 * Brute-force nearest neighbours, parallel over minority records.
 */
public final class Adasyn {
    private Adasyn() {}

    /** @return only the NEW synthetic rows (about targetTotal - currentCount of them). */
    public static double[][] generate(double[][] x, int[] y, int cls, int targetTotal, int k, long seed) {
        List<Integer> minIdx = new ArrayList<>();
        for (int i = 0; i < y.length; i++) if (y[i] == cls) minIdx.add(i);
        int m = minIdx.size();
        int need = targetTotal - m;
        if (m == 0 || need <= 0 || x.length < 2) return new double[0][];

        int kk = Math.min(k, x.length - 1);
        int kSame = Math.min(k, m - 1);
        double[] ratio = new double[m];
        int[][] sameNbrs = new int[m][];

        IntStream.range(0, m).parallel().forEach(a -> {
            int i = minIdx.get(a);
            // (1) share of other-class points among the k nearest neighbours in the WHOLE training set
            int[] nn = nearest(x, i, null, kk);
            int other = 0;
            for (int j : nn) if (y[j] != cls) other++;
            ratio[a] = kk == 0 ? 0 : (double) other / kk;
            // (2) nearest neighbours within the same class, used for interpolation
            sameNbrs[a] = kSame > 0 ? nearest(x, i, minIdx, kSame) : new int[0];
        });

        double sum = 0;
        for (double r : ratio) sum += r;
        if (sum == 0) java.util.Arrays.fill(ratio, 1.0); // nothing is "hard": spread evenly
        sum = 0;
        for (double r : ratio) sum += r;

        Random rnd = new Random(seed);
        List<double[]> out = new ArrayList<>(need);
        for (int a = 0; a < m; a++) {
            int g = (int) Math.round(ratio[a] / sum * need);
            double[] xi = x[minIdx.get(a)];
            for (int t = 0; t < g; t++) {
                double[] s = xi.clone();
                if (sameNbrs[a].length > 0) {
                    double[] xz = x[sameNbrs[a][rnd.nextInt(sameNbrs[a].length)]];
                    double lambda = rnd.nextDouble();
                    for (int f = 0; f < s.length; f++) s[f] = xi[f] + lambda * (xz[f] - xi[f]);
                }
                out.add(s);
            }
        }
        return out.toArray(new double[0][]);
    }

    /** k nearest rows to x[i] among all rows (or only among {@code candidates}), excluding i itself. */
    private static int[] nearest(double[][] x, int i, List<Integer> candidates, int k) {
        double[] bestD = new double[k];
        int[] bestJ = new int[k];
        java.util.Arrays.fill(bestD, Double.POSITIVE_INFINITY);
        java.util.Arrays.fill(bestJ, -1);
        int worst = 0;
        int n = candidates == null ? x.length : candidates.size();
        for (int t = 0; t < n; t++) {
            int j = candidates == null ? t : candidates.get(t);
            if (j == i) continue;
            double d = 0;
            for (int f = 0; f < x[i].length; f++) { double v = x[i][f] - x[j][f]; d += v * v; }
            if (d < bestD[worst]) {
                bestD[worst] = d;
                bestJ[worst] = j;
                worst = 0;
                for (int q = 1; q < k; q++) if (bestD[q] > bestD[worst]) worst = q;
            }
        }
        int cnt = 0;
        for (int j : bestJ) if (j >= 0) cnt++;
        int[] res = new int[cnt];
        int p = 0;
        for (int j : bestJ) if (j >= 0) res[p++] = j;
        return res;
    }
}
