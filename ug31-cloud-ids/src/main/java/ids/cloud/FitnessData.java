package ids.cloud;

import java.io.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * The data every fitness worker needs to score a feature subset (Member 2, parallel GOA-GA): the balanced training
 * rows and the validation rows, exactly as the coordinator prepared them (already split, numbered, scaled and
 * balanced on the training part only). The coordinator uploads it to S3 once per run; each worker downloads it once.
 *
 * Format: gzip of [magic, version, rows/cols of x train, values, y train, rows/cols of x val, values, y val].
 * Values are written as full doubles, so a worker scores exactly what the coordinator would score itself.
 */
public record FitnessData(double[][] xTrain, int[] yTrain, double[][] xVal, int[] yVal) {

    private static final int MAGIC = 0x55473331; // "UG31"
    private static final int VERSION = 1;

    public static byte[] encode(FitnessData d) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(bytes), 1 << 16))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            writeMatrix(out, d.xTrain());
            writeLabels(out, d.yTrain());
            writeMatrix(out, d.xVal());
            writeLabels(out, d.yVal());
        }
        return bytes.toByteArray();
    }

    public static FitnessData decode(InputStream raw) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(raw), 1 << 16))) {
            if (in.readInt() != MAGIC) throw new IOException("Not a UG-31 fitness data file");
            int version = in.readInt();
            if (version != VERSION) throw new IOException("Unsupported fitness data version " + version);
            double[][] xTrain = readMatrix(in);
            int[] yTrain = readLabels(in);
            double[][] xVal = readMatrix(in);
            int[] yVal = readLabels(in);
            if (xTrain.length != yTrain.length || xVal.length != yVal.length) throw new IOException("Rows and labels do not match");
            return new FitnessData(xTrain, yTrain, xVal, yVal);
        }
    }

    public int features() { return xTrain.length == 0 ? 0 : xTrain[0].length; }

    private static void writeMatrix(DataOutputStream out, double[][] x) throws IOException {
        int cols = x.length == 0 ? 0 : x[0].length;
        out.writeInt(x.length);
        out.writeInt(cols);
        for (double[] row : x) {
            if (row.length != cols) throw new IOException("Rows have different lengths");
            for (double v : row) out.writeDouble(v);
        }
    }

    private static double[][] readMatrix(DataInputStream in) throws IOException {
        int rows = in.readInt(), cols = in.readInt();
        if (rows < 0 || cols < 0) throw new IOException("Bad matrix size");
        double[][] x = new double[rows][cols];
        for (double[] row : x) for (int c = 0; c < cols; c++) row[c] = in.readDouble();
        return x;
    }

    private static void writeLabels(DataOutputStream out, int[] y) throws IOException {
        out.writeInt(y.length);
        for (int v : y) out.writeInt(v);
    }

    private static int[] readLabels(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0) throw new IOException("Bad label count");
        int[] y = new int[n];
        for (int i = 0; i < n; i++) y[i] = in.readInt();
        return y;
    }
}
