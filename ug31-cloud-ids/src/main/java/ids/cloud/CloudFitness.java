package ids.cloud;

import ids.eval.Results;
import ids.fs.GoaGa;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResponse;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Parallel GOA-GA coordinator (Member 2).
 *
 * GOA-GA itself runs here, unchanged. Whenever it needs new feature subsets scored, this evaluator puts one job per
 * subset on the fitness-jobs SQS queue and waits for the scores on the fitness-results queue. The scoring (training a
 * random forest on those columns and checking it on the validation rows) is done by FitnessWorker containers on
 * ECS Fargate. More workers = more subsets scored at the same time.
 *
 * The workers compute exactly what the local evaluator computes (GoaGa.fitness, same data, same seed), so the
 * selected features are identical; only the time changes. That is what the 1/2/4/8 worker experiment checks.
 *
 * Used from ids.Main with:  fitness=cloud  [project=ug31 region=us-east-1 bucket=... timeout=1800]
 * Queues are found by name (PROJECT-fitness-jobs, PROJECT-fitness-results, created by infra/goaga.tf).
 * The bucket defaults to PROJECT-models-ACCOUNT, the same bucket as the models.
 */
public final class CloudFitness implements GoaGa.Evaluator, AutoCloseable {

    private final SqsClient sqs;
    private final S3Client s3;
    private final String jobsUrl, resultsUrl, bucket, run, dataKey, model;
    private final double w;
    private final int trees;
    private final long seed;
    private final long timeoutMs;

    private int batch;
    private int subsets;
    private double workerSeconds, uploadSeconds, dataMegabytes;
    private final Map<String, Integer> perWorker = new TreeMap<>();
    private final List<Double> batchSeconds = new ArrayList<>();
    private final List<Integer> batchSizes = new ArrayList<>();

    private CloudFitness(SqsClient sqs, S3Client s3, String jobsUrl, String resultsUrl, String bucket, String run,
                         double w, String model, int trees, long seed, long timeoutMs) {
        this.sqs = sqs; this.s3 = s3; this.jobsUrl = jobsUrl; this.resultsUrl = resultsUrl; this.bucket = bucket;
        this.run = run; this.dataKey = "goaga/" + run + "/data.bin.gz";
        this.w = w; this.model = model; this.trees = trees; this.seed = seed; this.timeoutMs = timeoutMs;
    }

    /** Finds the queues and bucket, clears old jobs, and uploads the training and validation data once. */
    public static CloudFitness fromArgs(Map<String, String> a, FitnessData data, double w, String model, int trees, long seed) throws Exception {
        Region region = Region.of(a.getOrDefault("region", "us-east-1"));
        String project = a.getOrDefault("project", "ug31");
        SqsClient sqs = SqsClient.builder().region(region).build();
        S3Client s3 = S3Client.builder().region(region).build();
        String jobsUrl = sqs.getQueueUrl(r -> r.queueName(project + "-fitness-jobs")).queueUrl();
        String resultsUrl = sqs.getQueueUrl(r -> r.queueName(project + "-fitness-results")).queueUrl();
        String bucket = a.getOrDefault("bucket", project + "-models-" + accountFromQueueUrl(jobsUrl));
        String run = "goaga-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-s" + seed;
        long timeoutMs = Long.parseLong(a.getOrDefault("timeout", "1800")) * 1000;

        CloudFitness c = new CloudFitness(sqs, s3, jobsUrl, resultsUrl, bucket, run, w, model, trees, seed, timeoutMs);
        long purged = System.currentTimeMillis();
        c.clearQueues();
        c.upload(data);
        // SQS can take up to 60 s to finish clearing a queue, and may delete messages sent meanwhile.
        // Wait it out here, before GOA-GA's timer starts, so no job gets lost.
        long wait = 61_000 - (System.currentTimeMillis() - purged);
        if (wait > 0) {
            log(String.format("Waiting %.0f s for the queue clear-out to finish (not counted in the GOA-GA time)", wait / 1000.0));
            Thread.sleep(wait);
        }
        return c;
    }

    /** Queue URLs look like https://sqs.REGION.amazonaws.com/ACCOUNT/NAME. */
    static String accountFromQueueUrl(String url) {
        String[] parts = url.split("/");
        if (parts.length < 5) throw new IllegalArgumentException("Unexpected queue URL: " + url);
        return parts[3];
    }

    private void clearQueues() {
        for (String url : List.of(jobsUrl, resultsUrl)) {
            try {
                sqs.purgeQueue(r -> r.queueUrl(url));
            } catch (Exception e) {
                // Purging is allowed once a minute. Leftover messages are ignored anyway (they carry another run ID).
                log("Could not clear " + url + " (" + e.getClass().getSimpleName() + "), continuing");
            }
        }
    }

    private void upload(FitnessData data) throws Exception {
        long t = System.nanoTime();
        byte[] bytes = FitnessData.encode(data);
        s3.putObject(p -> p.bucket(bucket).key(dataKey), RequestBody.fromBytes(bytes));
        uploadSeconds = (System.nanoTime() - t) / 1e9;
        dataMegabytes = bytes.length / 1e6;
        log(String.format("Run %s: uploaded %d training + %d validation rows (%.1f MB) to s3://%s/%s in %.1f s",
                run, data.yTrain().length, data.yVal().length, dataMegabytes, bucket, dataKey, uploadSeconds));
    }

    @Override
    public double[][] score(List<boolean[]> masks) {
        batch++;
        long start = System.nanoTime();
        int n = masks.size();

        // 1. one job per subset, sent 10 at a time
        List<SendMessageBatchRequestEntry> entries = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String body = FitnessJob.toJson(new FitnessJob.Job(run, batch, i, dataKey, GoaGa.maskText(masks.get(i)), w, model, trees, seed));
            entries.add(SendMessageBatchRequestEntry.builder().id(Integer.toString(i)).messageBody(body).build());
            if (entries.size() == 10 || i == n - 1) { send(entries); entries = new ArrayList<>(); }
        }

        // 2. wait until every subset has a score
        double[][] out = new double[n][];
        Set<String> workers = new TreeSet<>();
        int received = 0;
        long lastProgress = System.currentTimeMillis();
        while (received < n) {
            List<Message> msgs = sqs.receiveMessage(r -> r.queueUrl(resultsUrl).maxNumberOfMessages(10).waitTimeSeconds(20)).messages();
            for (Message m : msgs) {
                sqs.deleteMessage(d -> d.queueUrl(resultsUrl).receiptHandle(m.receiptHandle()));
                FitnessJob.Result r;
                try { r = FitnessJob.parseResult(m.body()); } catch (IllegalArgumentException e) { continue; }
                if (!r.run().equals(run) || r.batch() != batch || r.index() < 0 || r.index() >= n || out[r.index()] != null) continue;
                out[r.index()] = new double[]{r.fitness(), r.accuracy()};
                received++;
                workers.add(r.worker());
                perWorker.merge(r.worker(), 1, Integer::sum);
                workerSeconds += r.seconds();
                lastProgress = System.currentTimeMillis();
            }
            if (System.currentTimeMillis() - lastProgress > timeoutMs) {
                throw new IllegalStateException("No fitness results for " + timeoutMs / 60000 + " minutes (" + received + " of " + n
                        + " in batch " + batch + "). Are the fitness workers running? Check ECS service " + "ug31-fitness and its log.");
            }
        }
        double sec = (System.nanoTime() - start) / 1e9;
        subsets += n;
        batchSeconds.add(sec);
        batchSizes.add(n);
        log(String.format("Batch %d: %d subset%s scored in %.1f s by %d worker%s", batch, n, n == 1 ? "" : "s", sec,
                workers.size(), workers.size() == 1 ? "" : "s"));
        return out;
    }

    private void send(List<SendMessageBatchRequestEntry> entries) {
        List<SendMessageBatchRequestEntry> left = entries;
        for (int attempt = 1; !left.isEmpty(); attempt++) {
            List<SendMessageBatchRequestEntry> batchEntries = left;
            SendMessageBatchResponse r = sqs.sendMessageBatch(b -> b.queueUrl(jobsUrl).entries(batchEntries));
            Set<String> failed = new HashSet<>();
            r.failed().forEach(f -> failed.add(f.id()));
            left = batchEntries.stream().filter(e -> failed.contains(e.id())).toList();
            if (!left.isEmpty() && attempt == 3) throw new IllegalStateException("Could not send " + left.size() + " fitness jobs");
        }
    }

    /** Adds the cloud numbers to the run's results JSON. */
    public void report(Results res) {
        res.put("fitnessMode", "cloud");
        res.put("fitnessRun", run);
        res.put("fitnessWorkersSeen", perWorker.size());
        res.put("fitnessBatches", batch);
        res.put("fitnessSubsetsScored", subsets);
        res.put("fitnessWorkerComputeSeconds", workerSeconds);
        res.put("fitnessUploadSeconds", uploadSeconds);
        res.put("fitnessDataMB", dataMegabytes);
        double total = batchSeconds.stream().mapToDouble(Double::doubleValue).sum();
        res.put("fitnessWaitSeconds", total);
        StringBuilder sb = new StringBuilder("{");
        perWorker.forEach((k, v) -> sb.append(sb.length() > 1 ? "," : "").append('"').append(k.replace("\"", "")).append("\":").append(v));
        res.putRaw("fitnessPerWorker", sb.append('}').toString());
        res.putRaw("fitnessBatchSizes", batchSizes.toString());
        System.out.printf("Cloud fitness: %d workers, %d batches, %d subsets, %.1f s waiting, %.1f s of worker compute%n",
                perWorker.size(), batch, subsets, total, workerSeconds);
        System.out.println("Subsets per worker: " + perWorker);
        StringBuilder ideal = new StringBuilder("{");
        for (int n : new int[]{1, 2, 4, 8}) {
            double sp = idealSpeedup(batchSizes, n);
            ideal.append(n > 1 ? "," : "").append('"').append(n).append("\":").append(String.format(Locale.ROOT, "%.2f", sp));
            System.out.printf(Locale.ROOT, "Best possible speed-up with %d workers for these batches: %.2fx%n", n, sp);
        }
        res.putRaw("fitnessIdealSpeedup", ideal.append('}').toString());
    }

    /**
     * Upper limit on the speed-up from n workers, if every subset took the same time and there was no overhead:
     * a batch of b subsets needs ceil(b/n) rounds instead of b, and GOA-GA must wait for each batch before the next.
     */
    static double idealSpeedup(List<Integer> batchSizes, int n) {
        long serial = 0, parallel = 0;
        for (int b : batchSizes) { serial += b; parallel += (b + n - 1) / n; }
        return parallel == 0 ? 1.0 : (double) serial / parallel;
    }

    /** Removes the uploaded data file. */
    @Override
    public void close() {
        try { s3.deleteObject(d -> d.bucket(bucket).key(dataKey)); } catch (Exception e) { log("Could not delete " + dataKey + ": " + e.getMessage()); }
        sqs.close();
        s3.close();
    }

    private static void log(String msg) { System.out.println(java.time.LocalTime.now().withNano(0) + " " + msg); }
}
