package ids.model;

import smile.base.cart.SplitRule;
import smile.classification.RandomForest;
import smile.data.DataFrame;
import smile.data.formula.Formula;
import smile.data.vector.IntVector;

import java.util.Arrays;
import java.util.SplittableRandom;

/**
 * Random forest via Smile 3.0.0. THE ONLY CLASS THAT TOUCHES SMILE.
 *
 * Reproducible: each tree gets its own seed derived from the run's seed, so the same settings give the same forest.
 * Smile only applies a tree seed if it is greater than 1 (otherwise that tree is randomly seeded), so the seeds are
 * drawn from [2, Long.MAX_VALUE).
 * Newer Smile versions use RandomForest.fit(Formula, DataFrame, RandomForest.Options); only this file would change.
 */
public final class SmileForest implements Classifier {
    private static final long serialVersionUID = 1L;

    private final int ntrees;
    private final long seed;
    private RandomForest model;
    private String[] names;

    public SmileForest(int ntrees, long seed) { this.ntrees = ntrees; this.seed = seed; }

    @Override public void fit(double[][] x, int[] y) {
        int d = x[0].length;
        names = new String[d];
        for (int k = 0; k < d; k++) names[k] = "f" + k;
        DataFrame df = DataFrame.of(x, names).merge(IntVector.of("label", y));
        int[] classWeight = new int[Arrays.stream(y).max().orElse(0) + 1];
        Arrays.fill(classWeight, 1);
        int mtry = Math.max(1, (int) Math.round(Math.sqrt(d)));
        int maxNodes = Math.max(2, x.length / 5);
        model = RandomForest.fit(Formula.lhs("label"), df, ntrees, mtry, SplitRule.GINI, 20, maxNodes, 5, 1.0,
                classWeight, new SplittableRandom(seed).longs(ntrees, 2, Long.MAX_VALUE));
    }

    @Override public int[] predict(double[][] x) {
        // Smile 3.0.0 binds the formula on predict, so the frame needs a "label" column.
        // Its values are ignored; zeros are a placeholder.
        DataFrame df = DataFrame.of(x, names).merge(IntVector.of("label", new int[x.length]));
        return model.predict(df);
    }
}
