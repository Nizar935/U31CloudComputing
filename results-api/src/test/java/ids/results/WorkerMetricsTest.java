package ids.results;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataResult;
import software.amazon.awssdk.services.cloudwatch.model.StatusCode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WorkerMetricsTest {
    private static final WorkerMetrics.Sample SINGLE = new WorkerMetrics.Sample(25, 512, 1024, 1);
    private static final WorkerMetrics.Sample TWO = new WorkerMetrics.Sample(40, 512, 1024, 2);

    @Test void estimatesFromReservedCapacityAndScalesToTenThousand() {
        var result = WorkerMetrics.estimate(60_000, 120_000, 5_000, Map.of(60_000L, SINGLE));
        assertEquals(0.02839 / 30, result.perTenThousand(), 1e-10);
        assertEquals(25, result.cpuPercent());
        assertEquals(1, result.minutes());
    }

    @Test void excludesEdgeMinutesAndAccountsForChangesInWorkerCount() {
        var result = WorkerMetrics.estimate(59_000, 181_000, 10_000,
                Map.of(0L, TWO, 60_000L, SINGLE, 120_000L, TWO, 180_000L, TWO));
        assertEquals(32.5, result.cpuPercent());
        assertEquals(1, result.minTasks());
        assertEquals(2, result.maxTasks());
        assertEquals(0.02839 * 1.5 * 122 / 3600, result.perTenThousand(), 1e-10);
    }

    @Test void refusesToGuessFromShortOrMissingReadings() {
        assertNull(WorkerMetrics.estimate(59_000, 119_999, 10, Map.of(60_000L, SINGLE)));
        assertNull(WorkerMetrics.estimate(60_000, 180_000, 100, Map.of(60_000L, SINGLE)));
        assertNull(WorkerMetrics.estimate(60_000, 120_000, 0, Map.of(60_000L, SINGLE)));
    }

    @Test void joinsIndependentSeriesByTimeAndRejectsIncompleteData() {
        var load = series("load", 25, 40);
        var cpu = series("cpu", 512, 512);
        var ram = series("memory", 1024, 1024);
        var tasks = series("tasks", 2, 1).toBuilder().timestamps(
                Instant.ofEpochSecond(120), Instant.ofEpochSecond(60)).build();
        assertEquals(Map.of(60_000L, SINGLE, 120_000L, TWO),
                WorkerMetrics.samples(List.of(load, cpu, ram, tasks)));
        assertTrue(WorkerMetrics.samples(List.of(load, cpu, tasks)).isEmpty());
        assertTrue(WorkerMetrics.samples(List.of(load, cpu, ram,
                tasks.toBuilder().statusCode(StatusCode.PARTIAL_DATA).build())).isEmpty());
    }

    private static MetricDataResult series(String id, double first, double second) {
        return MetricDataResult.builder().id(id).statusCode(StatusCode.COMPLETE)
                .timestamps(Instant.ofEpochSecond(60), Instant.ofEpochSecond(120)).values(first, second).build();
    }
}
