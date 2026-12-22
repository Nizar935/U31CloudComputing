package ids.model;

import ids.data.Dataset;
import ids.data.MinMaxScaler;
import ids.data.Synthetic;
import ids.fs.GoaGa;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class IdsModelTest {
    private static List<Map<String, String>> asRecords(Dataset ds, int n) {
        List<Map<String, String>> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Map<String, String> m = new HashMap<>();
            for (int f = 0; f < ds.features(); f++) m.put(ds.featureNames()[f], Double.toString(ds.x()[i][f]));
            out.add(m);
        }
        return out;
    }

    @Test
    void savedModelGivesTheSamePredictionsAfterLoading(@TempDir Path tmp) throws Exception {
        Dataset ds = Synthetic.make(2000, 3);
        MinMaxScaler scaler = new MinMaxScaler().fit(ds.x());
        boolean[] mask = new boolean[ds.features()];
        for (int f = 0; f < 8; f++) mask[f] = true;
        int[] cols = GoaGa.columns(mask);
        Classifier clf = new SmileForest(10, 5);
        clf.fit(GoaGa.project(scaler.transform(ds.x()), cols), ds.y());
        IdsModel model = new IdsModel(ds.schema(), scaler, cols, clf, ds.classNames(), Map.of("note", "test"));

        List<Map<String, String>> recs = asRecords(ds, 200);
        List<String> before = model.predictAll(recs);
        Path file = tmp.resolve("m.bin");
        model.save(file);
        IdsModel loaded = IdsModel.load(file);

        assertEquals(before, loaded.predictAll(recs));
        assertEquals(before.get(0), loaded.predict(recs.get(0)), "single-record call matches the batch call");
        assertEquals(8, loaded.usedColumns().size());
        assertEquals("test", loaded.info().get("note"));
        long right = 0;
        for (int i = 0; i < 200; i++) if (before.get(i).equals(ds.classNames()[ds.y()[i]])) right++;
        assertTrue(right > 150, "the model actually learned something, got " + right + "/200");
    }

    @Test
    void sameSeedGivesTheSameForest() {
        Dataset ds = Synthetic.make(1500, 4);
        SmileForest a = new SmileForest(20, 11), b = new SmileForest(20, 11);
        a.fit(ds.x(), ds.y());
        b.fit(ds.x(), ds.y());
        assertArrayEquals(a.predict(ds.x()), b.predict(ds.x()));
    }
}
