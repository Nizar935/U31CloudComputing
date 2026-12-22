package ids.data;

/** Min-max scaling to [0,1]. Fit on TRAINING data only, then apply the same scaler to validation and test. */
public final class MinMaxScaler implements java.io.Serializable {
    private static final long serialVersionUID = 1L;
    private double[] min, range;

    public MinMaxScaler fit(double[][] x) {
        int d = x[0].length;
        min = new double[d];
        range = new double[d];
        double[] max = new double[d];
        java.util.Arrays.fill(min, Double.POSITIVE_INFINITY);
        java.util.Arrays.fill(max, Double.NEGATIVE_INFINITY);
        for (double[] row : x)
            for (int k = 0; k < d; k++) {
                if (row[k] < min[k]) min[k] = row[k];
                if (row[k] > max[k]) max[k] = row[k];
            }
        for (int k = 0; k < d; k++) range[k] = max[k] - min[k] == 0 ? 1 : max[k] - min[k];
        return this;
    }

    public double[][] transform(double[][] x) {
        double[][] out = new double[x.length][x[0].length];
        for (int i = 0; i < x.length; i++)
            for (int k = 0; k < x[i].length; k++) out[i][k] = (x[i][k] - min[k]) / range[k];
        return out;
    }

    /** Scale one record. Values outside the training range simply fall outside [0,1]. */
    public double[] transform(double[] row) {
        double[] out = new double[row.length];
        for (int k = 0; k < row.length; k++) out[k] = (row[k] - min[k]) / range[k];
        return out;
    }
}
