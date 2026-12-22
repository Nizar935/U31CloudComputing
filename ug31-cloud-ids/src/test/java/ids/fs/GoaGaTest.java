package ids.fs;

import ids.data.Dataset;
import ids.data.Synthetic;
import ids.model.CentroidClassifier;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class GoaGaTest {
    @Test
    void sameSeedGivesSameSelectionAndKeepsTheInformativeFeatures() {
        Dataset ds = Synthetic.make(3000, 2);
        double[][] xTr = Arrays.copyOfRange(ds.x(), 0, 2000), xVal = Arrays.copyOfRange(ds.x(), 2000, 3000);
        int[] yTr = Arrays.copyOfRange(ds.y(), 0, 2000), yVal = Arrays.copyOfRange(ds.y(), 2000, 3000);
        GoaGa.Config cfg = new GoaGa.Config(8, 10, 0.1, 1.0, 0.00004, 3, 0.1, 0.1, 0.5, 5, true);
        GoaGa.Result r1 = new GoaGa(cfg, xTr, yTr, xVal, yVal, CentroidClassifier::new).run();
        GoaGa.Result r2 = new GoaGa(cfg, xTr, yTr, xVal, yVal, CentroidClassifier::new).run();
        assertArrayEquals(r1.mask(), r2.mask());
        // features 1,2,3,5,6,7 separate the attack classes in the synthetic data
        int found = 0;
        for (int f : new int[]{1, 2, 3, 5, 6, 7}) if (r1.mask()[f]) found++;
        assertTrue(found >= 5, "should keep most informative features, kept " + found);
        assertTrue(r1.selectedCount() < ds.features(), "should drop some features");
    }

    @Test
    void columnsAndProject() {
        int[] cols = GoaGa.columns(new boolean[]{false, true, true, false});
        assertArrayEquals(new int[]{1, 2}, cols);
        assertArrayEquals(new double[]{2, 3}, GoaGa.project(new double[][]{{1, 2, 3, 4}}, cols)[0]);
    }
}
