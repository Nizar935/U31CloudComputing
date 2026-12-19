package ids.model;

/** Minimal classifier contract so the pipeline does not depend on any one ML library. */
public interface Classifier {
    void fit(double[][] x, int[] y);
    int[] predict(double[][] x);
}
