package ids.eval;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MetricsTest {
    @Test
    void matchesHandCalculation() {
        // actual:    0 0 0 0 1 1 1 2
        // predicted: 0 0 0 1 1 1 0 2
        Metrics m = new Metrics(new int[]{0, 0, 0, 0, 1, 1, 1, 2}, new int[]{0, 0, 0, 1, 1, 1, 0, 2}, 3);
        assertEquals(6.0 / 8, m.accuracy(), 1e-12);
        assertEquals(3.0 / 4, m.precision(0), 1e-12);   // predicted 0: 4, correct 3
        assertEquals(3.0 / 4, m.recall(0), 1e-12);
        assertEquals(2.0 / 3, m.precision(1), 1e-12);
        assertEquals(2.0 / 3, m.recall(1), 1e-12);
        assertEquals(1.0 / 4, m.far(0), 1e-12);         // FP=1 of the 4 non-class-0 records
        assertEquals(1.0 / 5, m.far(1), 1e-12);         // FP=1 of the 5 non-class-1 records
        assertEquals(0, m.far(2), 1e-12);
        double wf1 = (4 * 0.75 + 3 * (2.0 / 3) + 1 * 1.0) / 8;
        assertEquals(wf1, m.weightedF1(), 1e-12);
    }

    @Test
    void resultsJsonContainsTheMetrics() {
        Metrics m = new Metrics(new int[]{0, 1}, new int[]{0, 1}, 2);
        Results r = new Results();
        r.put("name", "a \"quoted\" run");
        r.putMetrics("test", 5, m, 1.0, 0.1, new String[]{"Normal", "DoS"});
        String json = r.toJson();
        assertTrue(json.contains("\"name\": \"a \\\"quoted\\\" run\""));
        assertTrue(json.contains("\"accuracy\": 1.000000"));
        assertEquals(1.0, (Double) r.get("test.accuracy"), 1e-12);
    }
}
