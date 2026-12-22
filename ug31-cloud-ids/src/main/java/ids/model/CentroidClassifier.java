package ids.model;

/** Nearest-centroid stand-in. Only for smoke-testing the pipeline without an ML library. NOT the project's model. */
public final class CentroidClassifier implements Classifier {
    private static final long serialVersionUID = 1L;
    private double[][] centroids;
    private boolean[] present;

    @Override public void fit(double[][] x, int[] y) {
        int k = 0;
        for (int v : y) k = Math.max(k, v + 1);
        int d = x[0].length;
        centroids = new double[k][d];
        present = new boolean[k];
        int[] count = new int[k];
        for (int i = 0; i < x.length; i++) {
            count[y[i]]++;
            for (int f = 0; f < d; f++) centroids[y[i]][f] += x[i][f];
        }
        for (int c = 0; c < k; c++) {
            present[c] = count[c] > 0;
            for (int f = 0; f < d; f++) if (count[c] > 0) centroids[c][f] /= count[c];
        }
    }

    @Override public int[] predict(double[][] x) {
        int[] out = new int[x.length];
        for (int i = 0; i < x.length; i++) {
            double best = Double.POSITIVE_INFINITY;
            for (int c = 0; c < centroids.length; c++) {
                if (!present[c]) continue;
                double s = 0;
                for (int f = 0; f < x[i].length; f++) { double t = x[i][f] - centroids[c][f]; s += t * t; }
                if (s < best) { best = s; out[i] = c; }
            }
        }
        return out;
    }
}
