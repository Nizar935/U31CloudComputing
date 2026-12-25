package ids.data;

/**
 * A feature matrix with integer class labels (0..k-1).
 *
 * Text columns (proto, state, service, ...) are kept as text in {@code text[col][row]} (null for numeric columns),
 * and their cells in {@code x} are left empty (NaN) until the schema has been fitted on the training rows and
 * {@link #encodeText(int[])} has been called. This keeps the test rows out of the text numbering.
 */
public record Dataset(double[][] x, int[] y, String[] featureNames, String[] classNames, Schema schema, String[][] text) {
    public int size() { return x.length; }
    public int features() { return featureNames.length; }
    public int classes() { return classNames.length; }

    /** Learn the text numbering from {@code trainRows} only, then fill the text columns of x for every row. */
    public void encodeText(int[] trainRows) {
        if (text == null) return;
        schema.fit(text, trainRows);
        schema.encodeInto(x, text);
    }
}
