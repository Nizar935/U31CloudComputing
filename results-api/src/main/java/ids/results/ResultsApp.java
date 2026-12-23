package ids.results;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

public final class ResultsApp {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) throw usage();
        boolean aws = switch (System.getenv().getOrDefault("RESULTS_BACKEND", "local")) {
            case "aws" -> true;
            case "local" -> false;
            default -> throw new IllegalArgumentException("RESULTS_BACKEND must be local or aws");
        };
        String table = System.getenv().getOrDefault("RESULTS_TABLE", "ug31-results");
        try (var client = aws
                ? DynamoDbClient.builder().httpClientBuilder(UrlConnectionHttpClient.builder()).build()
                : localClient(System.getenv().getOrDefault("DYNAMODB_LOCAL_URL", "http://127.0.0.1:8000"))) {
            var store = new PredictionStore(client, table);
            switch (args[0]) {
                case "init-local" -> {
                    if (aws || args.length != 1) throw new IllegalArgumentException("init-local requires local mode");
                    PredictionStore.createTable(client, table);
                    System.out.println("Local table ready: " + table);
                }
                case "save" -> {
                    if (args.length != 5) throw usage();
                    var result = store.save(args[1], args[2], args[3], args[4]);
                    System.out.println(ResultsHttp.JSON.writeValueAsString(result));
                }
                case "check-run" -> {
                    if (args.length != 4) throw usage();
                    int expected = Integer.parseInt(args[3]);
                    if (!checkRun(store, args[1], args[2], expected)) {
                        throw new IllegalStateException("Stored record IDs do not match the replay");
                    }
                }
                case "compare-runs" -> {
                    if (args.length != 5) throw usage();
                    int expected = Integer.parseInt(args[4]);
                    ReplayReport.compare(ReplayReport.read(store, args[1], args[3], expected),
                            ReplayReport.read(store, args[2], args[3], expected));
                }
                case "serve" -> {
                    if (args.length > 2) throw usage();
                    int port = args.length == 2 ? Integer.parseInt(args[1]) : 8081;
                    String host = System.getenv().getOrDefault("RESULTS_BIND_HOST", "127.0.0.1");
                    if (host.isBlank()) throw new IllegalArgumentException("RESULTS_BIND_HOST must contain a host");
                    var server = ResultsHttp.start(store, new InetSocketAddress(host, port));
                    Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
                    System.out.printf("Results API listening on %s%n", server.getAddress());
                    new CountDownLatch(1).await();
                }
                default -> throw usage();
            }
        }
    }

    static boolean checkRun(PredictionStore store, String run, String filename, int expected) {
        var report = ReplayReport.read(store, run, filename, expected);
        report.printCounts();
        return report.complete();
    }

    static DynamoDbClient localClient(String url) {
        URI endpoint = URI.create(url);
        if (!"http".equals(endpoint.getScheme()) || endpoint.getHost() == null
                || !Set.of("localhost", "127.0.0.1", "[::1]").contains(endpoint.getHost())) {
            throw new IllegalArgumentException("DYNAMODB_LOCAL_URL must be a local HTTP address");
        }
        return DynamoDbClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).build();
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("Use init-local, serve [port], save <runId> <recordId> <modelVersion> <predictedClass>, check-run <runId> <csv-filename> <records-sent>, or compare-runs <baseline-run> <selected-run> <csv-filename> <records-sent>");
    }
}
