package ids;

import ids.balance.Balancer;
import ids.data.*;
import ids.eval.Metrics;
import ids.eval.Results;
import ids.fs.GoaGa;
import ids.model.Classifier;
import ids.model.IdsModel;
import ids.model.ModelFactory;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Supplier;

/**
 * Leakage-free Cloud-IDS pipeline:
 *  1 split 75/25 (stratified)  ->  2 carve validation out of the training part  ->  3 fit text numbering and scaler on training only
 *  4 balance (ADASYN + RUS) the training part only  ->  5 GOA-GA scored on the validation set
 *  6 train final model (all features vs selected features)  ->  7 evaluate once on the untouched test set
 *
 * Data (pick one; neither = built-in synthetic demo data):
 *   unsw=DIR       folder with the raw UNSW-NB15_1..4.csv files and NUSW-NB15_features.csv
 *                  sample=0.2 minclass=2000 (see UnswLoader), label=attack_cat (or Label for normal/attack)
 *   csv=FILE       a CSV with a header row, label=COLUMN
 *   drop=a,b,c     columns to leave out
 * Model:   model=smile|centroid trees=35 fstrees=35 (trees used inside GOA-GA; fewer is faster) seed=42
 * GOA-GA:  agents=15 iters=30 w=0.01
 *          fitness=cloud  score the feature subsets on ECS Fargate fitness workers instead of this machine
 *                         (Member 2's parallel GOA-GA; see PARALLEL-GOAGA.md). Extra: project=ug31 region=us-east-1
 * Output:  save=models/ids-model.bin (trained selected-features model)  results=results/run.json
 */
public final class Main {
    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (String s : args) { int i = s.indexOf('='); if (i > 0) a.put(s.substring(0, i).trim(), s.substring(i + 1).trim()); }
        long seed = Long.parseLong(a.getOrDefault("seed", "42"));
        int trees = Integer.parseInt(a.getOrDefault("trees", "35"));
        int fsTrees = Integer.parseInt(a.getOrDefault("fstrees", String.valueOf(trees)));
        String modelName = a.getOrDefault("model", "centroid");
        Supplier<Classifier> factory = ModelFactory.create(modelName, trees, seed);
        Supplier<Classifier> fsFactory = ModelFactory.create(modelName, fsTrees, seed);
        Set<String> drop = new HashSet<>(Arrays.asList(a.getOrDefault("drop", "").split(",")));

        Results res = new Results();
        res.put("started", LocalDateTime.now().withNano(0).toString());
        Dataset ds;
        if (a.containsKey("unsw")) {
            UnswLoader.Options o = new UnswLoader.Options(a.getOrDefault("label", "attack_cat"), drop,
                    Double.parseDouble(a.getOrDefault("sample", "0.2")), Integer.parseInt(a.getOrDefault("minclass", "2000")), seed);
            ds = UnswLoader.load(Path.of(a.get("unsw")), o);
            res.put("data", "UNSW-NB15 raw files: " + a.get("unsw"));
            res.put("sample", o.sample()); res.put("minclass", o.minPerClass());
        } else if (a.containsKey("csv")) {
            ds = CsvLoader.load(Path.of(a.get("csv")), a.getOrDefault("label", "label"), drop);
            res.put("data", "CSV: " + a.get("csv"));
        } else {
            ds = Synthetic.make(8000, seed);
            res.put("data", "synthetic demo data");
        }
        int k = ds.classes();
        System.out.printf("Loaded %d records, %d features, %d classes %s%n", ds.size(), ds.features(), k, Arrays.toString(ds.classNames()));
        System.out.printf("Settings: model=%s trees=%d fstrees=%d seed=%d%n", modelName, trees, fsTrees, seed);
        res.put("model", modelName); res.put("trees", trees); res.put("fstrees", fsTrees); res.put("seed", seed);
        res.put("records", ds.size()); res.put("features", ds.features());
        res.putList("classes", Arrays.asList(ds.classNames()));
        res.putList("dropped", drop.stream().filter(s -> !s.isBlank()).sorted().toList());

        // 1-2: split. Test keeps the class proportions of the loaded data and is not touched again until step 7.
        Splitter.Split s1 = Splitter.stratified(ds.y(), k, 0.25, seed);
        int[] trainIdx = s1.first(), testIdx = s1.second();
        int[] yTrainAll = Splitter.labels(ds.y(), trainIdx);
        Splitter.Split s2 = Splitter.stratified(yTrainAll, k, 0.20, seed + 1);
        int[] fitIdx = map(trainIdx, s2.first()), valIdx = map(trainIdx, s2.second());

        // text columns (proto, state, service): numbering learned from the training (fit) rows only, after the split
        ds.encodeText(fitIdx);
        res.put("textEncodingLearnedFrom", "training rows only (after the split)");

        double[][] xFit = Splitter.rows(ds.x(), fitIdx), xVal = Splitter.rows(ds.x(), valIdx), xTest = Splitter.rows(ds.x(), testIdx);
        int[] yFit = Splitter.labels(ds.y(), fitIdx), yVal = Splitter.labels(ds.y(), valIdx), yTest = Splitter.labels(ds.y(), testIdx);
        System.out.printf("Split: fit=%d validation=%d test=%d%n", yFit.length, yVal.length, yTest.length);
        res.put("fit", yFit.length); res.put("validation", yVal.length); res.put("test", yTest.length);

        // 3: scaler fitted on the training part only
        MinMaxScaler scaler = new MinMaxScaler().fit(xFit);
        xFit = scaler.transform(xFit); xVal = scaler.transform(xVal); xTest = scaler.transform(xTest);

        // 4: balance the training part only
        String before = counts(yFit, k);
        System.out.println("Class counts before balancing: " + before);
        Balancer.Balanced bal = Balancer.balance(xFit, yFit, k, Balancer.Config.paper());
        String after = counts(bal.y(), k);
        System.out.println("Class counts after balancing:  " + after);
        res.putRaw("countsBeforeBalancing", before); res.putRaw("countsAfterBalancing", after);

        // 5: GOA-GA on balanced training data, scored on the (unbalanced, untouched-by-resampling) validation set
        GoaGa.Config cfg = new GoaGa.Config(Integer.parseInt(a.getOrDefault("agents", "15")), Integer.parseInt(a.getOrDefault("iters", "30")),
                Double.parseDouble(a.getOrDefault("w", "0.01")), 1.0, 0.00004, 3, 0.1, 0.1, 0.5, seed, true);
        ids.cloud.CloudFitness cloud = "cloud".equals(a.get("fitness"))
                ? ids.cloud.CloudFitness.fromArgs(a, new ids.cloud.FitnessData(bal.x(), bal.y(), xVal, yVal), cfg.w(), modelName, fsTrees, seed)
                : null; // the data upload happens here, before the timer starts
        long t0 = System.nanoTime();
        GoaGa.Result fs = (cloud == null ? new GoaGa(cfg, bal.x(), bal.y(), xVal, yVal, fsFactory) : new GoaGa(cfg, ds.features(), cloud)).run();
        double fsSec = (System.nanoTime() - t0) / 1e9;
        if (cloud != null) { cloud.report(res); cloud.close(); } else res.put("fitnessMode", "local");
        System.out.printf("GOA-GA: %d of %d features selected in %.1fs (%d classifier trainings, %d cache hits)%n",
                fs.selectedCount(), ds.features(), fsSec, fs.trainings(), fs.cacheHits());
        List<String> selected = new ArrayList<>();
        for (int f = 0; f < fs.mask().length; f++) if (fs.mask()[f]) selected.add(ds.featureNames()[f]);
        System.out.println("Selected: " + String.join(" ", selected));
        res.put("agents", cfg.agents()); res.put("iterations", cfg.iterations()); res.put("w", cfg.w());
        res.put("goaGaSeconds", fsSec); res.put("goaGaTrainings", fs.trainings()); res.put("goaGaCacheHits", fs.cacheHits());
        res.put("bestValidationFitness", fs.fitness());
        res.putList("selectedFeatures", selected);

        // 6-7: same model, same untouched test records, all features vs selected features
        boolean[] all = new boolean[ds.features()];
        Arrays.fill(all, true);
        evaluate("ALL features", "testAllFeatures", all, bal, xTest, yTest, factory, ds, res);
        Classifier finalModel = evaluate("SELECTED features", "testSelectedFeatures", fs.mask(), bal, xTest, yTest, factory, ds, res);

        if (a.containsKey("save")) {
            Map<String, String> info = new LinkedHashMap<>();
            info.put("trained", LocalDateTime.now().withNano(0).toString());
            info.put("data", String.valueOf(res.get("data")));
            info.put("model", modelName + ", " + trees + " trees, seed " + seed);
            info.put("testAccuracy", String.valueOf(res.get("testSelectedFeatures.accuracy")));
            IdsModel m = new IdsModel(ds.schema(), scaler, GoaGa.columns(fs.mask()), finalModel, ds.classNames(), info);
            m.save(Path.of(a.get("save")));
            System.out.println("\nSaved trained model (selected features) to " + Path.of(a.get("save")).toAbsolutePath());
        }
        if (a.containsKey("results")) {
            res.put("finished", LocalDateTime.now().withNano(0).toString());
            res.write(Path.of(a.get("results")));
            System.out.println("Wrote results to " + Path.of(a.get("results")).toAbsolutePath());
        }
    }

    private static Classifier evaluate(String title, String key, boolean[] mask, Balancer.Balanced bal, double[][] xTest, int[] yTest,
                                       Supplier<Classifier> factory, Dataset ds, Results res) {
        int[] cols = GoaGa.columns(mask);
        Classifier clf = factory.get();
        long t0 = System.nanoTime();
        clf.fit(GoaGa.project(bal.x(), cols), bal.y());
        double trainSec = (System.nanoTime() - t0) / 1e9;
        t0 = System.nanoTime();
        int[] pred = clf.predict(GoaGa.project(xTest, cols));
        double predSec = (System.nanoTime() - t0) / 1e9;
        Metrics m = new Metrics(yTest, pred, ds.classes());
        System.out.printf("%n== %s (%d features) ==%n", title, cols.length);
        System.out.printf("accuracy=%.4f  weighted: precision=%.4f recall=%.4f F1=%.4f  macro FAR=%.4f%n",
                m.accuracy(), m.weightedPrecision(), m.weightedRecall(), m.weightedF1(), m.macroFar());
        System.out.printf("train time=%.2fs  predict time=%.3fs for %d test records%n", trainSec, predSec, yTest.length);
        System.out.print(m.perClassReport(ds.classNames()));
        res.putMetrics(key, cols.length, m, trainSec, predSec, ds.classNames());
        return clf;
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
