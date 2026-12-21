package ids.model;

/** Minimal classifier contract so the pipeline does not depend on any one ML library. Serializable so it can be saved. */
public interface Classifier extends java.io.Serializable {
    void fit(double[][] x, int[] y);
    int[] predict(double[][] x);
}
