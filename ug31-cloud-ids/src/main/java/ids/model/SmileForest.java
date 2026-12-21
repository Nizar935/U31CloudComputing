package ids.model;

import smile.base.cart.SplitRule;
import smile.classification.RandomForest;
import smile.data.DataFrame;
import smile.data.formula.Formula;
import smile.data.vector.IntVector;

/**
 * Random forest via Smile. THE ONLY CLASS THAT TOUCHES SMILE.
 *
 * Uses smile-core 3.0.0 (RandomForest.fit with 9 arguments). If your Smile version differs, only this
 * file needs changing: newer releases use RandomForest.fit(Formula, DataFrame, RandomForest.Options).
 */
public final class SmileForest implements Classifier {
    private final int ntrees;
    private RandomForest model;
    private String[] names;

    /** @param seed unused by this overload; kept so the constructor matches ModelFactory. */
    public SmileForest(int ntrees, long seed) { this.ntrees = ntrees; }

    @Override public void fit(double[][] x, int[] y) {
        int d = x[0].length;
        names = new String[d];
        for (int k = 0; k < d; k++) names[k] = "f" + k;
        DataFrame df = DataFrame.of(x, names).merge(IntVector.of("label", y));
        int mtry = Math.max(1, (int) Math.round(Math.sqrt(d)));
        int maxNodes = Math.max(2, x.length / 5);
        model = RandomForest.fit(Formula.lhs("label"), df, ntrees, mtry, SplitRule.GINI, 20, maxNodes, 5, 1.0);
    }

    @Override public int[] predict(double[][] x) {
        // Smile 3.0.0 binds the formula on predict, so the frame needs a "label" column.
        // Its values are ignored; zeros are a placeholder.
        DataFrame df = DataFrame.of(x, names).merge(IntVector.of("label", new int[x.length]));
        return model.predict(df);
    }
}
