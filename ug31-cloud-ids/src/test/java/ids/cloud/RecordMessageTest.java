package ids.cloud;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RecordMessageTest {
    @Test void mixedBatchKeepsModelAndRecordOrder() throws Exception {
        var ds = ids.data.Synthetic.make(100, 3);
        var scaler = new ids.data.MinMaxScaler().fit(ds.x());
        var fixed = new ids.model.Classifier() {
            public void fit(double[][] x, int[] y) {}
            public int[] predict(double[][] x) { return new int[x.length]; }
        };
        var all = new ids.model.IdsModel(ds.schema(), scaler, new int[]{0}, fixed, new String[]{"A"}, Map.of());
        var selected = new ids.model.IdsModel(ds.schema(), scaler, new int[]{0}, fixed, new String[]{"B"}, Map.of());
        var worker = new Worker(null, null, Map.of("all-features", all, "selected-features", selected),
                "local", "table", "selected-features", "test");
        String base = RecordMessage.toJson("run", "row", Map.of("proto", "tcp"));
        var defaults = RecordMessage.parse(base);
        var explicit = RecordMessage.parse(base.replace("{\"runId\"", "{\"modelVersion\":\"all-features\",\"runId\""));
        assertEquals(List.of("B", "A", "B"), worker.classify(List.of(defaults, explicit, defaults)));
    }

    @Test
    void roundTrip() {
        String body = RecordMessage.toJson("run-1", "f.csv:7", Map.of("proto", "tcp", "sbytes", "1540"));
        RecordMessage m = RecordMessage.parse(body);
        assertEquals("run-1", m.runId());
        assertEquals("f.csv:7", m.recordId());
        assertEquals("tcp", m.features().get("proto"));
        assertEquals("1540", m.features().get("sbytes"));
    }

    @Test
    void readsTheLambdaShape() {
        // The shape Member 3's TrafficReplay and IngestionLambda produce.
        RecordMessage m = RecordMessage.parse(
                "{\"runId\":\"first-run\",\"recordId\":\"UNSW-NB15_1.csv:1\",\"features\":{\"proto\":\"udp\",\"ct_src_ltm\":\"1\",\"sport\":\"\"}}");
        assertEquals("first-run", m.runId());
        assertEquals("udp", m.features().get("proto"));
        assertEquals("", m.features().get("sport"));
        assertEquals(3, m.features().size());
    }

    @Test
    void spacesInNamesAreRemoved() {
        RecordMessage m = RecordMessage.parse("{\"runId\":\"r\",\"recordId\":\"a\",\"features\":{\"ct_src_ ltm\":\"2\"}}");
        assertEquals("2", m.features().get("ct_src_ltm"));
    }

    @Test
    void brokenMessagesAreRejected() {
        for (String bad : List.of("not json", "[]",
                "{\"recordId\":\"x\",\"features\":{\"a\":\"1\"}}",
                "{\"runId\":\"r\",\"features\":{\"a\":\"1\"}}",
                "{\"runId\":\"r\",\"recordId\":\"x\"}",
                "{\"runId\":\"r\",\"recordId\":\"x\",\"features\":{}}")) {
            assertThrows(IllegalArgumentException.class, () -> RecordMessage.parse(bad), bad);
        }
    }

    @Test
    void percentile() {
        List<Long> v = List.of(10L, 20L, 30L, 40L, 50L, 60L, 70L, 80L, 90L, 100L);
        assertEquals(50L, Report.pct(v, 50));
        assertEquals(100L, Report.pct(v, 95));
        assertEquals(10L, Report.pct(List.of(10L), 95));
    }
}
