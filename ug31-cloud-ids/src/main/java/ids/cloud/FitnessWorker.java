package ids.cloud;

import ids.fs.GoaGa;
import ids.model.ModelFactory;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

import java.net.InetAddress;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Parallel GOA-GA fitness worker (Member 2). Several copies run as containers on ECS Fargate (service ug31-fitness).
 *
 * Loop: take ONE job from the fitness-jobs queue -> train a random forest on that feature subset and score it on the
 * validation rows (GoaGa.fitness, the same code the laptop uses) -> put the score on the fitness-results queue ->
 * delete the job. Taking one job at a time spreads a batch evenly over the workers.
 *
 * The training and validation data are downloaded from S3 the first time a run's job arrives, then kept in memory.
 * If a worker stops mid-job, the job is not deleted, so it reappears after the queue's visibility timeout and another
 * worker does it.
 *
 * Environment (set by infra/goaga.tf): JOBS_QUEUE_URL, RESULTS_QUEUE_URL, DATA_BUCKET, AWS_REGION.
 */
public final class FitnessWorker {

    public static void main(String[] args) throws Exception {
        String jobsUrl = required("JOBS_QUEUE_URL");
        String resultsUrl = required("RESULTS_QUEUE_URL");
        String bucket = required("DATA_BUCKET");
        Region region = Region.of(env("AWS_REGION", "us-east-1"));
        String workerId = hostName();

        SqsClient sqs = SqsClient.builder().region(region).build();
        S3Client s3 = S3Client.builder().region(region).build();
        AtomicBoolean running = new AtomicBoolean(true);
        Thread mainThread = Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            running.set(false);
            try { mainThread.join(25_000); } catch (InterruptedException ignored) { }
        }));

        log("Fitness worker " + workerId + " reading " + jobsUrl);
        String loadedKey = null;
        FitnessData data = null;
        int done = 0;
        while (running.get()) {
            List<Message> msgs;
            try {
                msgs = sqs.receiveMessage(r -> r.queueUrl(jobsUrl).maxNumberOfMessages(1).waitTimeSeconds(20)).messages();
            } catch (Exception e) {
                log("Could not read the queue: " + e.getMessage());
                Thread.sleep(5_000);
                continue;
            }
            for (Message m : msgs) {
                final FitnessJob.Job job;
                try {
                    job = FitnessJob.parseJob(m.body());
                } catch (IllegalArgumentException e) {
                    log("Bad job, leaving it for the dead-letter queue: " + e.getMessage());
                    continue;
                }
                try {
                    if (!job.dataKey().equals(loadedKey)) {
                        long t = System.nanoTime();
                        data = null; // let the old run's data be freed first
                        data = FitnessData.decode(s3.getObjectAsBytes(g -> g.bucket(bucket).key(job.dataKey())).asInputStream());
                        loadedKey = job.dataKey();
                        log(String.format("Loaded %s: %d training + %d validation rows in %.1f s", job.dataKey(),
                                data.yTrain().length, data.yVal().length, (System.nanoTime() - t) / 1e9));
                    }
                    boolean[] mask = GoaGa.maskFromText(job.mask());
                    if (mask.length != data.features()) throw new IllegalArgumentException("mask has " + mask.length + " features, data has " + data.features());

                    long t = System.nanoTime();
                    double[] score = GoaGa.fitness(data.xTrain(), data.yTrain(), data.xVal(), data.yVal(), mask,
                            ModelFactory.create(job.model(), job.trees(), job.seed()).get(), job.w());
                    double sec = (System.nanoTime() - t) / 1e9;

                    String result = FitnessJob.toJson(new FitnessJob.Result(job.run(), job.batch(), job.index(), score[0], score[1], sec, workerId));
                    sqs.sendMessage(s -> s.queueUrl(resultsUrl).messageBody(result));
                    sqs.deleteMessage(d -> d.queueUrl(jobsUrl).receiptHandle(m.receiptHandle()));
                    done++;
                    log(String.format("Batch %d #%d: %d features, accuracy %.4f, %.1f s (%d done)", job.batch(), job.index(),
                            countTrue(mask), score[1], sec, done));
                } catch (Exception | OutOfMemoryError e) {
                    log("Job failed, it will be retried: " + e);
                }
            }
        }
        log("Stopped after " + done + " jobs");
    }

    private static int countTrue(boolean[] m) { int c = 0; for (boolean b : m) if (b) c++; return c; }

    private static String required(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) throw new IllegalStateException("Set the environment variable " + name);
        return v;
    }
    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
    private static String hostName() {
        try { return InetAddress.getLocalHost().getHostName(); } catch (Exception e) { return "fitness-" + UUID.randomUUID(); }
    }
    private static void log(String msg) { System.out.println(java.time.Instant.now() + " " + msg); }
}
