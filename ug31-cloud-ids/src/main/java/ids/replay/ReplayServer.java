package ids.replay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ids.data.HeldOutReplay;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.Select;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntConsumer;

/** Runs beside the dashboard in the same Fargate task. Only the dashboard can reach this port. */
public final class ReplayServer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> MODELS = List.of("all-features", "selected-features");

    record Request(String token, String model, int count, int rate) {
        List<String> versions() {
            if ("both".equals(model)) return MODELS;
            if (model == null || !MODELS.contains(model)) throw new IllegalArgumentException();
            return List.of(model);
        }
    }

    record Run(String id, String version, int accepted) {}
    record State(String token, String phase, int count, int rate, List<Run> runs) {}
    interface Sender {
        void send(Request request, Run run, IntConsumer progress) throws Exception;
    }
    interface Storage {
        void await(String run, int count) throws Exception;
    }

    private final Sender sender;
    private final Storage storage;
    private final ExecutorService executor;
    private final Instant deadline;
    private volatile State state = new State(UUID.randomUUID().toString(), "ready", 0, 0, List.of());

    ReplayServer(Sender sender, Storage storage, ExecutorService executor, Instant deadline) {
        this.sender = sender;
        this.storage = storage;
        this.executor = executor;
        this.deadline = deadline;
    }

    public static void main(String[] args) throws Exception {
        String bucket = System.getenv("REPLAY_BUCKET");
        String endpoint = System.getenv("RECORDS_ENDPOINT");
        Instant deadline = Instant.parse(System.getenv("REPLAY_EXPIRES"));
        Path file = Files.createTempDirectory("replay").resolve("heldout-42.csv");
        Path answers = file.resolveSibling("labels.csv");
        try (var s3 = S3Client.create()) {
            s3.getObject(r -> r.bucket(bucket).key("datasets/seed42-v1/inputs/heldout-42.csv"), file);
            s3.getObject(r -> r.bucket(bucket).key("datasets/seed42-v1/scoring/labels.csv"), answers);
        }
        var credentials = DefaultCredentialsProvider.builder().build();
        var results = DynamoDbClient.create();
        String table = System.getenv("RESULTS_TABLE");
        var pool = Executors.newSingleThreadExecutor();
        ReplayServer replay = new ReplayServer((request, run, progress) -> {
            String[] options = { file.toString(), run.id(), Integer.toString(request.count()),
                    Integer.toString(request.rate()), endpoint };
            int status = TrafficReplay.replay(options, (uri, body) -> {
                if (!Instant.now().isBefore(deadline)) throw new IllegalStateException("Session expired");
                return AwsTrafficReplay.request(uri, body, credentials.resolveCredentials());
            }, run.version(), progress);
            if (status != 0) throw new IOException("Not all records were accepted");
        }, (run, count) -> awaitResults(results, table, run, count, deadline), pool, deadline);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8082), 0);
        server.createContext("/replay", replay::handle);
        server.createContext("/scores", ReplayScores.load(file, answers)::handle);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(0);
            pool.shutdownNow();
            results.close();
            credentials.close();
        }));
        server.start();
    }

    State state() { return state; }

    // SQS acceptance can be well ahead of prediction storage under load.
    private static void awaitResults(DynamoDbClient db, String table, String run, int count, Instant deadline)
            throws IOException, InterruptedException {
        long delay = count > 10_000 ? 10000 : 1000;
        while (Instant.now().isBefore(deadline)) {
            int stored = 0;
            for (var page : db.queryPaginator(q -> q.tableName(table).keyConditionExpression("runId = :run")
                    .expressionAttributeValues(Map.of(":run", AttributeValue.fromS(run)))
                    .consistentRead(true).select(Select.COUNT))) {
                stored += page.count();
            }
            if (stored == count) return;
            if (stored > count) throw new IOException("Unexpected results for " + run);
            Thread.sleep(delay);
            delay = Math.min(10_000, delay * 2);
        }
        throw new IOException("Session expired while waiting for predictions");
    }

    synchronized int start(Request request) {
        if (request == null || request.count() < 1 || request.count() > HeldOutReplay.LIMIT
                || request.rate() < 1 || request.rate() > 400) return 400;
        List<String> versions = request.versions();
        if ("sending".equals(state.phase()) || "storing".equals(state.phase()) || !state.token().equals(request.token())) return 409;
        long seconds = (long) Math.ceil((double) request.count() / request.rate()) * versions.size();
        if (!Instant.now().plusSeconds(seconds + 5).isBefore(deadline)) return 422;

        String batch = "h42-" + UUID.randomUUID().toString().substring(0, 12);
        // Keep the requested size and rate available after the sender session ends.
        String suffix = versions.size() == 2 ? batch + "-n" + request.count() + "-r" + request.rate() : batch + "-single-n" + request.count();
        var runs = versions.stream().map(v -> new Run(v + "-" + suffix, v, 0)).toList();
        state = new State(UUID.randomUUID().toString(), "sending", request.count(), request.rate(), runs);
        executor.execute(() -> send(request, runs));
        return 202;
    }

    private void send(Request request, List<Run> runs) {
        String phase = "complete";
        try {
            for (var run : runs) {
                state = new State(state.token(), "sending", request.count(), request.rate(), state.runs());
                sender.send(request, run, count -> {
                    var updated = state.runs().stream().map(item -> item.id().equals(run.id())
                            ? new Run(run.id(), run.version(), count) : item).toList();
                    state = new State(state.token(), "sending", request.count(), request.rate(), updated);
                });
                if (state.runs().stream().noneMatch(r -> r.id().equals(run.id()) && r.accepted() == request.count())) {
                    throw new IOException("Incomplete replay");
                }
                state = new State(state.token(), "storing", request.count(), request.rate(), state.runs());
                storage.await(run.id(), request.count());
            }
        } catch (Exception e) {
            phase = "incomplete";
            System.err.println("Replay stopped: " + e.getClass().getSimpleName());
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally {
            state = new State(state.token(), phase, request.count(), request.rate(), state.runs());
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            int code = 200;
            if ("POST".equals(exchange.getRequestMethod())) {
                try {
                    var bytes = exchange.getRequestBody().readNBytes(513);
                    code = bytes.length > 512 ? 413 : start(JSON.readValue(bytes, Request.class));
                } catch (IllegalArgumentException | IOException e) {
                    code = 400;
                }
            } else if (!"GET".equals(exchange.getRequestMethod())) code = 405;
            byte[] data = JSON.writeValueAsBytes(state);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, data.length);
            exchange.getResponseBody().write(data);
        }
    }
}
