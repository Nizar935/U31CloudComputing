package ids.ingest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class LocalReceiver {
    public static void main(String[] args) throws IOException {
        if (args.length > 2) throw new IllegalArgumentException("Usage: java -jar traffic-ingestion.jar [port] [queue-dir]");
        int port = args.length == 0 ? 8080 : Integer.parseInt(args[0]);
        Path directory = args.length > 1 ? Path.of(args[1]) : Path.of(System.getProperty("java.io.tmpdir"), "ug31-records");
        Files.createDirectories(directory);
        HttpServer server = start(port, directory);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
        System.out.printf("POST http://127.0.0.1:%d/records%nQueue directory: %s%n",
                server.getAddress().getPort(), directory.toAbsolutePath());
    }

    public static HttpServer start(int port, Path directory) throws IOException {
        Ingestion ingestion = new Ingestion(message -> store(directory, message));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", exchange -> handle(exchange, ingestion));
        server.start();
        return server;
    }

    private static void store(Path directory, String message) throws IOException {
        Path pending = Files.createTempFile(directory, "record-", ".tmp");
        try {
            Files.writeString(pending, message, StandardCharsets.UTF_8);
            String name = pending.getFileName().toString().replace(".tmp", ".json");
            // A worker looking for JSON files should only see complete records.
            Files.move(pending, pending.resolveSibling(name), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static void handle(HttpExchange exchange, Ingestion ingestion) throws IOException {
        try (exchange) {
            Ingestion.Reply reply = Ingestion.checkRoute(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Content-Type"));
            if (reply == null) reply = ingestion.accept(exchange.getRequestBody().readNBytes(Ingestion.MAX_BODY_BYTES + 1));
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            if (reply.status() == 405) exchange.getResponseHeaders().set("Allow", "POST");
            exchange.sendResponseHeaders(reply.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
