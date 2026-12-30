package ids.fs;

import ids.cloud.FitnessData;
import ids.data.Dataset;
import ids.data.Synthetic;
import ids.model.CentroidClassifier;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Parallel GOA-GA must find exactly what the laptop finds. This runs GOA-GA twice on the same data and seed:
 * once with the local evaluator, once with an evaluator that does what the cloud does (data through the
 * FitnessData file format, subsets as "0101" text, scored one at a time with GoaGa.fitness). Same result expected.
 */
class GoaGaEvaluatorTest {

    @Test
    void cloudStyleScoringGivesTheSameSelection() throws Exception {
        Dataset ds = Synthetic.make(1500, 42);
        int n = ds.size(), split = n * 3 / 4;
        double[][] x = ds.x();
        int[] y = ds.y();
        double[][] xTr = new double[split][], xVal = new double[n - split][];
        int[] yTr = new int[split], yVal = new int[n - split];
        for (int i = 0; i < n; i++) {
            if (i < split) { xTr[i] = x[i]; yTr[i] = y[i]; } else { xVal[i - split] = x[i]; yVal[i - split] = y[i]; }
        }
        GoaGa.Config cfg = new GoaGa.Config(8, 6, 0.01, 1.0, 0.00004, 3, 0.1, 0.1, 0.5, 7L, false);

        GoaGa.Result local = new GoaGa(cfg, xTr, yTr, xVal, yVal, CentroidClassifier::new).run();

        // what a fitness worker receives: the data file, decoded
        FitnessData shipped = FitnessData.decode(new ByteArrayInputStream(FitnessData.encode(new FitnessData(xTr, yTr, xVal, yVal))));
        List<Integer> batchSizes = new ArrayList<>();
        GoaGa.Evaluator cloudLike = masks -> {
            batchSizes.add(masks.size());
            double[][] out = new double[masks.size()][];
            for (int i = 0; i < masks.size(); i++) {
                boolean[] mask = GoaGa.maskFromText(GoaGa.maskText(masks.get(i)));
                out[i] = GoaGa.fitness(shipped.xTrain(), shipped.yTrain(), shipped.xVal(), shipped.yVal(), mask, new CentroidClassifier(), cfg.w());
            }
            return out;
        };
        GoaGa remote = new GoaGa(cfg, xTr[0].length, cloudLike);
        GoaGa.Result viaCloud = remote.run();

        assertArrayEquals(local.mask(), viaCloud.mask());
        assertEquals(local.fitness(), viaCloud.fitness(), 0.0);
        assertEquals(local.accuracy(), viaCloud.accuracy(), 0.0);
        assertArrayEquals(local.bestPerIteration(), viaCloud.bestPerIteration(), 0.0);
        assertEquals(local.trainings(), viaCloud.trainings());
        assertEquals(local.trainings(), batchSizes.stream().mapToInt(Integer::intValue).sum(), "each new subset is scored once");
        assertEquals(remote.batches(), batchSizes.size());
        assertEquals(8, batchSizes.get(0), "the first batch is the whole starting population");
    }

    @Test
    void maskTextRoundTrip() {
        boolean[] m = {true, false, false, true, true};
        assertEquals("10011", GoaGa.maskText(m));
        assertArrayEquals(m, GoaGa.maskFromText("10011"));
        assertThrows(IllegalArgumentException.class, () -> GoaGa.maskFromText("10x1"));
    }
}
