package ids.balance;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class BalancerTest {
    private static int[] counts(int[] y, int k) { int[] c = new int[k]; for (int v : y) c[v]++; return c; }

    @Test
    void growsSmallClassesShrinksHugeOnesAndLeavesTheRestAlone() {
        // classes: 0 = huge (500), 1 = middle (100), 2 = small (20); thresholds scaled down from the paper's
        Random r = new Random(1);
        int n = 620;
        double[][] x = new double[n][3];
        int[] y = new int[n];
        for (int i = 0; i < n; i++) {
            y[i] = i < 500 ? 0 : (i < 600 ? 1 : 2);
            for (int f = 0; f < 3; f++) x[i][f] = y[i] * 2 + r.nextGaussian();
        }
        Balancer.Config cfg = new Balancer.Config(50, 150, 300, 0.8, 5, 7);
        Balancer.Balanced b = Balancer.balance(x, y, 3, cfg);
        int[] c = counts(b.y(), 3);
        assertEquals(400, c[0], "more than 300 -> keep 80%");
        assertEquals(100, c[1], "between the thresholds -> unchanged");
        assertTrue(c[2] >= 140 && c[2] <= 160, "fewer than 50 -> ADASYN up to about 150, got " + c[2]);
    }

    @Test
    void syntheticRowsStayInsideTheMinorityRegion() {
        double[][] x = new double[60][2];
        int[] y = new int[60];
        for (int i = 0; i < 60; i++) { y[i] = i < 50 ? 0 : 1; x[i][0] = y[i] == 1 ? 10 + i % 3 : i % 7; x[i][1] = y[i]; }
        for (double[] s : Adasyn.generate(x, y, 1, 30, 3, 1)) {
            assertTrue(s[0] >= 10 && s[0] <= 12, "interpolated between minority neighbours");
            assertEquals(1, s[1], 1e-9);
        }
    }
}
