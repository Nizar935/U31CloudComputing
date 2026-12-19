package ids.fs;

import ids.model.Classifier;

import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Hybrid Grasshopper Optimisation + Genetic Algorithm feature selection (Bakro et al., Algorithm 2).
 *
 * Each agent is one candidate: a position in [0,1]^d, one value per feature. Feature k is selected when
 * position[k] > threshold. (The paper does not spell out this continuous-to-subset step; a threshold is the usual choice.)
 * Fitness = accuracy on the VALIDATION set + w * (1 - selected/total)   (paper, Equation 2).
 *
 * Per iteration: (1) GOA move of all agents toward the target using Equation 8, (2) GA step: tournament selection,
 * arithmetic crossover, Gaussian mutation; a child replaces agent i only if it scores better (Algorithm 2, step 12).
 * The paper's pseudocode updates agents one at a time; here each phase is done for all agents together so the
 * fitness evaluations inside a phase are independent and can run in parallel (or as separate cloud tasks).
 *
 * GOA constants f=0.5, l=1.5 and cMax/cMin come from the original GOA reference implementation, not from Bakro et al.
 */
public final class GoaGa {
    public record Config(int agents, int iterations, double w, double cMax, double cMin, int tournament,
                         double mutationProb, double mutationSigma, double threshold, long seed, boolean parallel) {
        /** M = 15 agents and T = 30 iterations as in the paper; w, mutation settings are our own choices. */
        public static Config paper() { return new Config(15, 30, 0.1, 1.0, 0.00004, 3, 0.1, 0.1, 0.5, 42L, true); }
    }

    public record Result(boolean[] mask, double fitness, double accuracy, int trainings, int cacheHits, double[] bestPerIteration) {
        public int selectedCount() { int c = 0; for (boolean b : mask) if (b) c++; return c; }
    }

    private static final double F = 0.5, L = 1.5;
    private final Config cfg;
    private final double[][] xTr, xVal;
    private final int[] yTr, yVal;
    private final Supplier<Classifier> factory;
    private final int d;
    private final ConcurrentHashMap<String, double[]> cache = new ConcurrentHashMap<>();
    private final AtomicInteger trainings = new AtomicInteger(), hits = new AtomicInteger();

    public GoaGa(Config cfg, double[][] xTr, int[] yTr, double[][] xVal, int[] yVal, Supplier<Classifier> factory) {
        this.cfg = cfg; this.xTr = xTr; this.yTr = yTr; this.xVal = xVal; this.yVal = yVal; this.factory = factory;
        this.d = xTr[0].length;
    }

    public Result run() {
        Random rnd = new Random(cfg.seed());
        int n = cfg.agents();
        double[][] pos = new double[n][d];
        for (double[] p : pos) for (int k = 0; k < d; k++) p[k] = rnd.nextDouble();
        double[] fit = evaluateAll(pos);

        int best = argmax(fit);
        double[] target = pos[best].clone();
        double targetFit = fit[best];
        double[] history = new double[cfg.iterations()];

        for (int t = 0; t < cfg.iterations(); t++) {
            double c = cfg.cMax() - t * (cfg.cMax() - cfg.cMin()) / cfg.iterations();

            // GOA: every agent moves (Equation 8); the target is the best position found so far
            double[][] moved = move(pos, c, target);
            double[] movedFit = evaluateAll(moved);
            pos = moved;
            fit = movedFit;
            best = argmax(fit);
            if (fit[best] > targetFit) { targetFit = fit[best]; target = pos[best].clone(); }

            // GA: one child per agent; child replaces agent i only if better
            double[][] kids = new double[n][];
            for (int i = 0; i < n; i++) kids[i] = makeChild(pos, fit, rnd);
            double[] kidFit = evaluateAll(kids);
            for (int i = 0; i < n; i++) {
                if (kidFit[i] > fit[i]) { pos[i] = kids[i]; fit[i] = kidFit[i]; }
                if (fit[i] > targetFit) { targetFit = fit[i]; target = pos[i].clone(); }
            }
            history[t] = targetFit;
        }

        boolean[] mask = toMask(target);
        double[] v = evaluate(target);
        return new Result(mask, v[0], v[1], trainings.get(), hits.get(), history);
    }

    // ---- GOA move (Equation 8): new = c * sum_j [ c*(ub-lb)/2 * s(|xj-xi|) * (xj-xi)/dij ] + target, clipped to [0,1] ----
    private double[][] move(double[][] pos, double c, double[] target) {
        int n = pos.length;
        double[][] out = new double[n][d];
        for (int i = 0; i < n; i++) {
            double[] sum = new double[d];
            for (int j = 0; j < n; j++) {
                if (j == i) continue;
                double dist = 0;
                for (int k = 0; k < d; k++) { double v = pos[j][k] - pos[i][k]; dist += v * v; }
                dist = Math.sqrt(dist);
                double r = 2 + (dist % 2);                       // distance mapped into [2,4) as in the reference code
                double s = F * Math.exp(-r / L) - Math.exp(-r);  // social force: repel close, attract mid-range
                for (int k = 0; k < d; k++) sum[k] += c * 0.5 * s * (pos[j][k] - pos[i][k]) / (dist + 1e-12);
            }
            for (int k = 0; k < d; k++) out[i][k] = clip(c * sum[k] + target[k]);
        }
        return out;
    }

    // ---- GA: tournament selection, arithmetic crossover (positions are continuous), Gaussian mutation with clipping ----
    private double[] makeChild(double[][] pos, double[] fit, Random rnd) {
        double[] p1 = pos[tournament(fit, rnd)], p2 = pos[tournament(fit, rnd)];
        double alpha = rnd.nextDouble();
        double[] child = new double[d];
        for (int k = 0; k < d; k++) {
            child[k] = alpha * p1[k] + (1 - alpha) * p2[k];
            if (rnd.nextDouble() < cfg.mutationProb()) child[k] += rnd.nextGaussian() * cfg.mutationSigma();
            child[k] = clip(child[k]);
        }
        return child;
    }

    private int tournament(double[] fit, Random rnd) {
        int winner = rnd.nextInt(fit.length);
        for (int t = 1; t < cfg.tournament(); t++) {
            int c = rnd.nextInt(fit.length);
            if (fit[c] > fit[winner]) winner = c;
        }
        return winner;
    }

    // ---- fitness (Equation 2): validation accuracy + w * (1 - selected/total); results cached per feature subset ----
    private double[] evaluateAll(double[][] positions) {
        double[] out = new double[positions.length];
        IntStream s = IntStream.range(0, positions.length);
        (cfg.parallel() ? s.parallel() : s).forEach(i -> out[i] = evaluate(positions[i])[0]);
        return out;
    }

    private double[] evaluate(double[] position) {
        boolean[] mask = toMask(position);
        StringBuilder key = new StringBuilder(d);
        for (boolean b : mask) key.append(b ? '1' : '0');
        double[] cached = cache.get(key.toString());
        if (cached != null) { hits.incrementAndGet(); return cached; }

        int[] cols = columns(mask);
        Classifier clf = factory.get();
        clf.fit(project(xTr, cols), yTr);
        int[] pred = clf.predict(project(xVal, cols));
        int ok = 0;
        for (int i = 0; i < pred.length; i++) if (pred[i] == yVal[i]) ok++;
        double acc = (double) ok / pred.length;
        double fitness = acc + cfg.w() * (1.0 - (double) cols.length / d);
        trainings.incrementAndGet();
        double[] v = {fitness, acc};
        cache.putIfAbsent(key.toString(), v);
        return v;
    }

    private boolean[] toMask(double[] position) {
        boolean[] m = new boolean[d];
        int any = 0, arg = 0;
        for (int k = 0; k < d; k++) {
            m[k] = position[k] > cfg.threshold();
            if (m[k]) any++;
            if (position[k] > position[arg]) arg = k;
        }
        if (any == 0) m[arg] = true; // never evaluate an empty feature set
        return m;
    }

    public static int[] columns(boolean[] mask) {
        int c = 0;
        for (boolean b : mask) if (b) c++;
        int[] cols = new int[c];
        int p = 0;
        for (int k = 0; k < mask.length; k++) if (mask[k]) cols[p++] = k;
        return cols;
    }

    public static double[][] project(double[][] x, int[] cols) {
        double[][] out = new double[x.length][cols.length];
        for (int i = 0; i < x.length; i++) for (int c = 0; c < cols.length; c++) out[i][c] = x[i][cols[c]];
        return out;
    }

    private static int argmax(double[] a) { int b = 0; for (int i = 1; i < a.length; i++) if (a[i] > a[b]) b = i; return b; }
    private static double clip(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }
}
