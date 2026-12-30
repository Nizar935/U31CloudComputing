package ids.results;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.*;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

/** Attribute worker usage to the time between the first enqueue and last prediction. */
final class WorkerMetrics {
    // AWS AmazonECS London price list, Linux x86 on-demand, USD/hour, December 2026.
    private static final double VCPU = 0.04656, GIB = 0.00511;
    private static final long MINUTE = 60_000;
    private static final String PROJECT = System.getenv("METRICS_PROJECT");

    record Sample(double cpuPercent, double reservedCpu, double memoryMiB, double tasks) {}
    record Usage(double cpuPercent, int minutes, double perTenThousand, double minTasks, double maxTasks) {}

    private static final class Client {
        static final CloudWatchClient CLOUD = CloudWatchClient.builder()
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(4))
                        .apiCallAttemptTimeout(Duration.ofSeconds(3))).build();
    }

    static boolean enabled() {
        return PROJECT != null && !PROJECT.isBlank() && "eu-west-2".equals(System.getenv("AWS_REGION"));
    }

    static Map<Long, Sample> load(ReplayReport a, ReplayReport b) {
        if (!enabled()) return Map.of();
        Instant start = Instant.ofEpochMilli(Math.min(a.firstQueued(), b.firstQueued())).truncatedTo(ChronoUnit.MINUTES);
        Instant end = Instant.ofEpochMilli(Math.max(a.lastStored(), b.lastStored())).truncatedTo(ChronoUnit.MINUTES);
        if (!end.isAfter(start) || end.isAfter(start.plus(2, ChronoUnit.HOURS))
                || start.isBefore(Instant.now().minus(15, ChronoUnit.DAYS))) return Map.of();
        try {
            var response = Client.CLOUD.getMetricData(r -> r.startTime(start).endTime(end)
                    .metricDataQueries(query("load", "AWS/ECS", "CPUUtilization"),
                            query("cpu", "ECS/ContainerInsights", "CpuReserved"),
                            query("memory", "ECS/ContainerInsights", "MemoryReserved"),
                            query("tasks", "ECS/ContainerInsights", "RunningTaskCount")));
            return samples(response.metricDataResults());
        } catch (SdkException e) {
            System.err.println("Worker metrics unavailable: " + e.getClass().getSimpleName());
            return Map.of();
        }
    }

    private static MetricDataQuery query(String id, String namespace, String metric) {
        return MetricDataQuery.builder().id(id).metricStat(s -> s.period(60).stat("Average")
                .metric(m -> m.namespace(namespace).metricName(metric).dimensions(
                        Dimension.builder().name("ClusterName").value(PROJECT + "-cluster").build(),
                        Dimension.builder().name("ServiceName").value(PROJECT + "-worker").build()))).build();
    }

    static Map<Long, Sample> samples(List<MetricDataResult> series) {
        var data = new HashMap<String, Map<Long, Double>>();
        for (var s : series) {
            if (s.statusCode() != StatusCode.COMPLETE || s.timestamps().size() != s.values().size()) return Map.of();
            var values = new HashMap<Long, Double>();
            for (int i = 0; i < s.timestamps().size(); i++) {
                values.put(s.timestamps().get(i).toEpochMilli(), s.values().get(i));
            }
            data.put(s.id(), values);
        }
        var result = new HashMap<Long, Sample>();
        if (!data.keySet().containsAll(List.of("load", "cpu", "memory", "tasks"))) return result;
        data.get("load").forEach((time, load) -> {
            Double cpu = data.get("cpu").get(time), memory = data.get("memory").get(time), tasks = data.get("tasks").get(time);
            if (cpu != null && cpu > 0 && memory != null && memory > 0 && tasks != null && tasks > 0 && load >= 0) {
                result.put(time, new Sample(load, cpu, memory, tasks));
            }
        });
        return result;
    }

    // Exclude partial minutes shared with another run. Require every full minute.
    static Usage estimate(long start, long end, int count, Map<Long, Sample> samples) {
        if (start <= 0 || end <= start || count <= 0 || end - start > 7_200_000) return null;
        long first = (start - 1) / MINUTE + 1, stop = end / MINUTE;
        if (first >= stop) return null;
        var points = LongStream.range(first, stop).mapToObj(m -> samples.get(m * MINUTE)).toList();
        if (points.contains(null)) return null;
        var tasks = points.stream().mapToDouble(Sample::tasks).summaryStatistics();
        double load = points.stream().mapToDouble(Sample::cpuPercent).average().orElseThrow();
        // Average reservations are per task. Match them to that minute's running count.
        double hourly = points.stream().mapToDouble(p ->
                p.tasks() * (p.reservedCpu() * VCPU + p.memoryMiB() * GIB) / 1024).average().orElseThrow();
        double cost = hourly * (end - start) / 3_600_000.0 * 10_000 / count;
        return new Usage(load, points.size(), cost, tasks.getMin(), tasks.getMax());
    }
}
