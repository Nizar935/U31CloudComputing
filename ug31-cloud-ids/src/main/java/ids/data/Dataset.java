package ids.data;

/** A numeric feature matrix with integer class labels (0..k-1). */
public record Dataset(double[][] x, int[] y, String[] featureNames, String[] classNames) {
    public int size() { return x.length; }
    public int features() { return featureNames.length; }
    public int classes() { return classNames.length; }
}
