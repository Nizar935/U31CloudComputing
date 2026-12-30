package ids.replay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReplayScoresTest {
    private final ReplayScores scores = new ReplayScores(List.of("Normal", "Generic", "Normal"));

    @Test void scoresBothModelsAgainstTheSamePrefix() {
        var pair = new ReplayScores.Pair(new String[]{"Normal", "Generic"}, new String[]{"Normal", "Normal"});
        var report = scores.compare(pair);
        assertEquals(List.of("Normal", "Generic"), report.actual());
        assertEquals(1, report.baseline().accuracy());
        assertEquals(0.5, report.selected().accuracy());
        assertEquals(0.25, report.selected().precision());
        assertEquals(0.5, report.selected().recall());
        assertEquals(1.0 / 3, report.selected().f1(), 1e-9);
        assertEquals(0.5, report.selected().macroFar());
        assertTrue(report.missing().contains("Worms"));
        assertNull(scores.compare(new ReplayScores.Pair(new String[]{"Normal"}, new String[]{"Generic"})).baseline().macroFar());
    }

    @Test void rejectsChangedDataUnknownClassesAndIncompletePairs(@TempDir Path directory) throws Exception {
        Path copy = Files.writeString(directory.resolve("changed.csv"), "Normal,0\n");
        assertThrows(IOException.class, () -> ReplayScores.load(copy, copy));
        assertThrows(IllegalArgumentException.class, () -> scores.compare(new ReplayScores.Pair(
                new String[]{"Normal"}, new String[]{"Unknown"})));
        assertThrows(IllegalArgumentException.class, () -> scores.compare(new ReplayScores.Pair(
                new String[]{"Normal"}, new String[]{"Normal", "Normal"})));
    }
}
