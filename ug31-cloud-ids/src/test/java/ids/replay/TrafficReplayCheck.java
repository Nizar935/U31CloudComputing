package ids.replay;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Run from the repository root with a JDK. Uses only a loopback HTTP receiver. */
public final class TrafficReplayCheck {
    private static final String SOURCE = "ug31-cloud-ids/src/main/java/ids/replay/TrafficReplay.java";
    private static final String CSV = "data/UNSW-NB15_1.csv";

    public static void main(String[] args) throws Exception {
        checkDelivery(false);
        checkDelivery(true);
    }

    private static void checkDelivery(boolean rejectLast) throws Exception {
        List<String> bodies = new ArrayList<>();
        List<Long> arrivals = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/records", exchange -> {
            try (exchange) {
                arrivals.add(System.nanoTime());
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                int status = rejectLast && bodies.size() == 10 ? 422 : 202;
                if (!exchange.getRequestMethod().equals("POST")
                        || !"application/json".equals(exchange.getRequestHeaders().getFirst("Content-Type"))) {
                    status = 400;
                }
                exchange.sendResponseHeaders(status, -1);
            }
        });
        server.start();
        String output;
        String run = rejectLast ? "rejection-check" : "rate-check";
        try {
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/records";
            Process process = new ProcessBuilder(java, "--source", "17", SOURCE, CSV, run, "10",
                    rejectLast ? "10" : "1", endpoint).redirectErrorStream(true).start();
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("Replay timed out");
            }
            output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            require(process.exitValue() == (rejectLast ? 1 : 0), output);
        } finally {
            server.stop(0);
        }
        require(bodies.size() == 10, "Expected ten received records");
        for (int i = 0; i < bodies.size(); i++) {
            String body = bodies.get(i);
            require(body.contains("\"recordId\":\"UNSW-NB15_1.csv:" + (i + 1) + "\""), "Missing record ID");
            require(body.contains("\"runId\":\"" + run + "\""), "Missing run ID");
            require(!body.contains("\"attack_cat\"") && !body.contains("\"Label\""), "Label sent as input");
        }
        require(bodies.get(0).contains("\"srcip\":\"59.166.0.0\""), "First row or source IP changed");
        if (rejectLast) {
            require(output.contains("UNSW-NB15_1.csv:10 returned HTTP 422"), output);
            require(output.contains("Attempted 10, accepted 9, unconfirmed 1"), output);
        } else {
            double elapsed = (arrivals.get(9) - arrivals.get(0)) / 1_000_000_000.0;
            require(elapsed >= 8 && elapsed <= 12, "Unexpected first-to-last interval: " + elapsed);
            require(output.contains("Attempted 10, accepted 10, unconfirmed 0"), output);
            System.out.printf(Locale.ROOT, "First to tenth arrival: %.2f seconds at 1 record/second%n", elapsed);
        }
        System.out.print(output);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
