package ids.replay;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.StringJoiner;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.IntConsumer;

public final class TrafficReplay {
    private record Receipt(String id, String payload, int attempt, int status) {
        boolean retryable() {
            return status == 0 || status == 429 || status == 502 || status == 503 || status == 504;
        }
    }

    private static void submit(HttpClient client, HttpRequest request, String id, String payload, int attempt,
                               ArrayBlockingQueue<Receipt> receipts) {
        client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .whenComplete((response, failure) -> receipts.add(
                        new Receipt(id, payload, attempt, failure == null ? response.statusCode() : 0)));
    }
    // The four raw CSVs have no header. Column 44's name in the feature guide contains a stray space.
    private static final String[] FEATURES = (
            "srcip sport dstip dsport proto state dur sbytes dbytes sttl dttl sloss dloss service " +
            "Sload Dload Spkts Dpkts swin dwin stcpb dtcpb smeansz dmeansz trans_depth res_bdy_len " +
            "Sjit Djit Stime Ltime Sintpkt Dintpkt tcprtt synack ackdat is_sm_ips_ports ct_state_ttl " +
            "ct_flw_http_mthd is_ftp_login ct_ftp_cmd ct_srv_src ct_srv_dst ct_dst_ltm ct_src_ltm " +
            "ct_src_dport_ltm ct_dst_sport_ltm ct_dst_src_ltm").split(" ");

    public static void main(String[] args) throws InterruptedException {
        try {
            System.exit(replay(args, TrafficReplay::plainRequest));
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("Replay stopped: " + e.getMessage());
            System.exit(1);
        }
    }

    private static HttpRequest plainRequest(URI endpoint, String body) {
        return HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    static int replay(String[] args, BiFunction<URI, String, HttpRequest> requestFactory)
            throws IOException, InterruptedException {
        return replay(args, requestFactory, null, count -> {});
    }

    static int replay(String[] args, BiFunction<URI, String, HttpRequest> requestFactory,
                      String model, IntConsumer progress)
            throws IOException, InterruptedException {
        if (args.length < 4 || args.length > 5) {
            System.err.println("Usage: TrafficReplay <raw.csv> <run-id> <limit> <records-per-second> [endpoint]");
            return 2;
        }
        Path file = Path.of(args[0]);
        String runId = args[1];
        int limit = Integer.parseInt(args[2]);
        double rate = Double.parseDouble(args[3]);
        if (runId.isBlank() || limit < 1 || !Double.isFinite(rate) || rate <= 0) {
            throw new IllegalArgumentException("Supply a run ID, a positive row limit and a positive finite rate.");
        }

        URI endpoint = args.length == 5 ? URI.create(args[4]) : null;
        HttpClient client = endpoint == null ? null : HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build();
        long interval = Math.round(1_000_000_000.0 / rate);
        // Only the signed dashboard sender uses concurrent delivery. Keep CLI requests sequential.
        int capacity = model == null ? 1 : 6;
        var receipts = new ArrayBlockingQueue<Receipt>(capacity);
        int pending = 0;
        boolean stopped = false;
        long lastStart = 0;
        int rows = 0;
        int accepted = 0;
        int retries = 0;
        try (BufferedReader reader = Files.newBufferedReader(file)) {
            String line;
            while (pending > 0 || (!stopped && rows < limit)) {
                if (pending > 0 && (pending == capacity || rows == limit || stopped || !receipts.isEmpty())) {
                    Receipt receipt = receipts.take();
                    pending--;
                    if (receipt.status() == 202) {
                        progress.accept(++accepted);
                    } else if (model != null && !stopped && receipt.retryable() && receipt.attempt() < 3) {
                        // Sign again, keeping both IDs so an unconfirmed first delivery cannot add a second result.
                        Thread.sleep(250L << (receipt.attempt() - 1));
                        HttpRequest retry = requestFactory.apply(endpoint, receipt.payload());
                        lastStart = System.nanoTime();
                        pending++;
                        retries++;
                        submit(client, retry, receipt.id(), receipt.payload(), receipt.attempt() + 1, receipts);
                    } else {
                        System.err.printf("%s delivery unconfirmed (status %d)%n", receipt.id(), receipt.status());
                        if (model != null || receipt.status() == 401 || receipt.status() == 403) stopped = true;
                    }
                    continue;
                }
                line = reader.readLine();
                if (line == null) {
                    stopped = true;
                    continue;
                }
                if (rows == 0 && line.startsWith("\uFEFF")) {
                    line = line.substring(1);
                }
                String id = file.getFileName() + ":" + (rows + 1);
                String payload = payload(runId, id, line, model);
                if (rows > 0) {
                    TimeUnit.NANOSECONDS.sleep(interval - (System.nanoTime() - lastStart));
                }
                if (endpoint == null) {
                    lastStart = System.nanoTime();
                    rows++;
                    System.out.println(payload);
                    continue;
                }
                HttpRequest request = requestFactory.apply(endpoint, payload);
                lastStart = System.nanoTime();
                rows++;
                pending++;
                submit(client, request, id, payload, 1, receipts);
            }
        }
        if (endpoint == null) {
            System.err.printf("Previewed %d records%n", rows);
        } else {
            System.err.printf("Attempted %d, accepted %d, unconfirmed %d, retries %d%n", rows, accepted, rows - accepted, retries);
            if (rows != accepted || (model != null && rows != limit)) return 1;
        }
        return 0;
    }

    private static String payload(String runId, String id, String line, String model) {
        String[] cells = line.split(",", -1);
        if (model == null) {
            if (cells.length != FEATURES.length + 2) {
                throw new IllegalArgumentException(id + ": expected a headerless 49-column UNSW-NB15 traffic row.");
            }
            String label = cells[cells.length - 1].trim();
            if (!(label.equals("0") || label.equals("1"))) {
                throw new IllegalArgumentException(id + ": expected a binary label in the final column.");
            }
        } else if (cells.length != FEATURES.length) {
            throw new IllegalArgumentException(id + ": expected 47 held-out inputs without labels.");
        }
        // Keep the original field values as text for the worker's training-time preprocessing.
        StringJoiner features = new StringJoiner(",", "{", "}");
        for (int i = 0; i < FEATURES.length; i++) {
            features.add(quote(FEATURES[i]) + ":" + quote(cells[i].trim()));
        }
        String choice = model == null ? "" : ",\"modelVersion\":" + quote(model);
        return "{\"runId\":" + quote(runId) + ",\"recordId\":" + quote(id) + choice + ",\"features\":" + features + "}";
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c < 32) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                if (c == '"' || c == '\\') out.append('\\');
                out.append(c);
            }
        }
        return out.append('"').toString();
    }
}
