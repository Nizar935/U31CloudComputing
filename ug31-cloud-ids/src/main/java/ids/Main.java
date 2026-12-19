package ids;

import ids.balance.Balancer;
import ids.data.*;
import ids.eval.Metrics;
import ids.fs.GoaGa;
import ids.model.Classifier;
import ids.model.ModelFactory;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Supplier;

/**
 * Leakage-free Cloud-IDS pipeline:
 *  1 split 75/25 (stratified)  ->  2 carve validation out of the training part  ->  3 fit scaler on training only
 *  4 balance (ADASYN + RUS) the training part only  ->  5 GOA-GA scored on the validation set
 *  6 train final model (all features vs selected features)  ->  7 evaluate once on the untouched test set
 *
 * Args (key=value): csv=path label=attack_cat drop=id,label model=smile|centroid trees=35 agents=15 iters=30 w=0.1 seed=42
 * No csv= means the built-in synthetic demo data.
 */
public final class Main {
    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (String s : args) { int i = s.indexOf('='); if (i > 0) a.put(s.substring(0, i), s.substring(i + 1)); }
        long seed = Long.parseLong(a.getOrDefault("seed", "42"));
        int trees = Integer.parseInt(a.getOrDefault("trees", "35"));
        String modelName = a.getOrDefault("model", "centroid");
        Supplier<Classifier> factory = ModelFactory.create(modelName, trees, seed);

        Dataset ds = a.containsKey("csv")
                ? CsvLoader.load(Path.of(a.get("csv")), a.getOrDefault("label", "label"), new HashSet<>(Arrays.asList(a.getOrDefault("drop", "").split(","))))
                : Synthetic.make(8000, seed);
        int k = ds.classes();
        System.out.printf("Loaded %d records, %d features, %d classes %s%n", ds.size(), ds.features(), k, Arrays.toString(ds.classNames()));

        // 1-2: split. Test keeps the real class proportions and is not touched again until step 7.
        Splitter.Split s1 = Splitter.stratified(ds.y(), k, 0.25, seed);
        int[] trainIdx = s1.first(), testIdx = s1.second();
        int[] yTrainAll = Splitter.labels(ds.y(), trainIdx);
        Splitter.Split s2 = Splitter.stratified(yTrainAll, k, 0.20, seed + 1);
        int[] fitIdx = map(trainIdx, s2.first()), valIdx = map(trainIdx, s2.second());

        double[][] xFit = Splitter.rows(ds.x(), fitIdx), xVal = Splitter.rows(ds.x(), valIdx), xTest = Splitter.rows(ds.x(), testIdx);
        int[] yFit = Splitter.labels(ds.y(), fitIdx), yVal = Splitter.labels(ds.y(), valIdx), yTest = Splitter.labels(ds.y(), testIdx);
        System.out.printf("Split: fit=%d validation=%d test=%d%n", yFit.length, yVal.length, yTest.length);

        // 3: scaler fitted on the training part only
        MinMaxScaler scaler = new MinMaxScaler().fit(xFit);
        xFit = scaler.transform(xFit); xVal = scaler.transform(xVal); xTest = scaler.transform(xTest);

        // 4: balance the training part only
        System.out.println("Class counts before balancing: " + counts(yFit, k));
        Balancer.Balanced bal = Balancer.balance(xFit, yFit, k, Balancer.Config.paper());
        System.out.println("Class counts after balancing:  " + counts(bal.y(), k));

        // 5: GOA-GA on balanced training data, scored on the (unbalanced, untouched-by-resampling) validation set
        GoaGa.Config cfg = new GoaGa.Config(Integer.parseInt(a.getOrDefault("agents", "15")), Integer.parseInt(a.getOrDefault("iters", "30")),
                Double.parseDouble(a.getOrDefault("w", "0.1")), 1.0, 0.00004, 3, 0.1, 0.1, 0.5, seed, true);
        long t0 = System.nanoTime();
        GoaGa.Result fs = new GoaGa(cfg, bal.x(), bal.y(), xVal, yVal, factory).run();
        double fsSec = (System.nanoTime() - t0) / 1e9;
        System.out.printf("GOA-GA: %d of %d features selected in %.1fs (%d classifier trainings, %d cache hits)%n",
                fs.selectedCount(), ds.features(), fsSec, fs.trainings(), fs.cacheHits());
        StringBuilder sel = new StringBuilder();
        for (int f = 0; f < fs.mask().length; f++) if (fs.mask()[f]) sel.append(ds.featureNames()[f]).append(' ');
        System.out.println("Selected: " + sel);

        // 6-7: same model, same untouched test records, all features vs selected features
        boolean[] all = new boolean[ds.features()];
        Arrays.fill(all, true);
        evaluate("ALL features", all, bal, xTest, yTest, factory, ds);
        evaluate("SELECTED features", fs.mask(), bal, xTest, yTest, factory, ds);
    }

    private static void evaluate(String label, boolean[] mask, Balancer.Balanced bal, double[][] xTest, int[] yTest,
                                 Supplier<Classifier> factory, Dataset ds) {
        int[] cols = GoaGa.columns(mask);
        Classifier clf = factory.get();
        long t0 = System.nanoTime();
        clf.fit(GoaGa.project(bal.x(), cols), bal.y());
        double trainSec = (System.nanoTime() - t0) / 1e9;
        t0 = System.nanoTime();
        int[] pred = clf.predict(GoaGa.project(xTest, cols));
        double predSec = (System.nanoTime() - t0) / 1e9;
        Metrics m = new Metrics(yTest, pred, ds.classes());
        System.out.printf("%n== %s (%d features) ==%n", label, cols.length);
        System.out.printf("accuracy=%.4f  weighted: precision=%.4f recall=%.4f F1=%.4f  macro FAR=%.4f%n",
                m.accuracy(), m.weightedPrecision(), m.weightedRecall(), m.weightedF1(), m.macroFar());
        System.out.printf("train time=%.2fs  predict time=%.3fs for %d test records%n", trainSec, predSec, yTest.length);
        System.out.print(m.perClassReport(ds.classNames()));
    }

    private static int[] map(int[] base, int[] local) {
        int[] out = new int[local.length];
        for (int i = 0; i < local.length; i++) out[i] = base[local[i]];
        return out;
    }

    private static String counts(int[] y, int k) {
        int[] c = new int[k];
        for (int v : y) c[v]++;
        return Arrays.toString(c);
    }
}
