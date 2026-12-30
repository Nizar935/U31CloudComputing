package ids.ingest;

import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class IngestionTest {
    @Test void keepsOnlyKnownModelVersionsOutsideTheFeatures() throws Exception {
        var row = (ObjectNode) Ingestion.JSON.readTree(replay().lines().findFirst().orElseThrow());
        var queued = new ArrayList<String>();
        var receiver = new Ingestion(queued::add);
        for (String version : List.of("all-features", "selected-features")) {
            row.put("modelVersion", version);
            assertEquals(202, receiver.accept(Ingestion.JSON.writeValueAsBytes(row)).status());
            assertEquals(row, Ingestion.JSON.readTree(queued.get(queued.size() - 1)));
        }
        row.put("modelVersion", "unknown");
        assertEquals(400, receiver.accept(Ingestion.JSON.writeValueAsBytes(row)).status());
        assertEquals(2, queued.size());
    }
    private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    private static final Path REPLAY = ROOT.resolve("ug31-cloud-ids/src/main/java/ids/replay/TrafficReplay.java");
    @TempDir Path queue;

    private String replay(String... extra) throws Exception {
        var args = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "--source", "17",
                REPLAY.toString(), ROOT.resolve("data/UNSW-NB15_4.csv").toString(), "meeting", "2", "10"));
        args.addAll(List.of(extra));
        Process child = new ProcessBuilder(args).redirectErrorStream(true).start();
        if (!child.waitFor(30, TimeUnit.SECONDS)) {
            child.destroyForcibly();
            fail("Replay timed out");
        }
        String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, child.exitValue(), output);
        return output;
    }

    @Test void replayReachesLocalQueueAndRetainsItsContentsAfterShutdown() throws Exception {
        HttpServer server = LocalReceiver.start(0, queue);
        try {
            String output = replay("http://127.0.0.1:" + server.getAddress().getPort() + "/records");
            assertTrue(output.contains("Attempted 2, accepted 2, unconfirmed 0"), output);
        } finally {
            server.stop(0);
        }
        var ids = new HashSet<String>();
        try (var paths = Files.list(queue)) {
            var messages = paths.toList();
            assertEquals(2, messages.size());
            for (var path : messages) {
                assertTrue(path.toString().endsWith(".json"));
                var record = Ingestion.JSON.readTree(Files.readString(path));
                assertEquals("meeting", record.get("runId").textValue());
                ids.add(record.get("recordId").textValue());
                assertEquals(47, record.get("features").size());
                assertFalse(record.get("features").has("attack_cat"));
                assertFalse(record.get("features").has("Label"));
            }
        }
        assertEquals(Set.of("UNSW-NB15_4.csv:1", "UNSW-NB15_4.csv:2"), ids);
    }

    @Test void rejectsInvalidHttpRequestsBeforeWriting() throws Exception {
        HttpServer server = LocalReceiver.start(0, queue);
        try {
            URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/records");
            HttpClient client = HttpClient.newHttpClient();
            assertEquals(405, client.send(HttpRequest.newBuilder(uri).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(404, post(client, uri.resolve("/other"), "application/json", "{}"));
            assertEquals(415, post(client, uri, "text/plain", "{}"));
            assertEquals(413, post(client, uri, "application/json", " ".repeat(Ingestion.MAX_BODY_BYTES + 1)));
            assertEquals(400, post(client, uri, "application/json", "{}"));
            assertEquals(400, post(client, uri, "application/json", "{"));
            String body = replay().lines().findFirst().orElseThrow();
            ObjectNode row = (ObjectNode) Ingestion.JSON.readTree(body);
            ObjectNode features = (ObjectNode) row.get("features");
            features.remove("proto");
            features.put("Label", "1");
            assertEquals(400, post(client, uri, "application/json", row.toString()));
            features.remove("Label");
            features.put("proto", 1);
            assertEquals(400, post(client, uri, "application/json", row.toString()));
            assertEquals(400, post(client, uri, "application/json", body + " {}"));
            assertEquals(400, post(client, uri, "application/json", body.replace("\"runId\":", "\"runId\":\"other\",\"runId\":")));
            try (var files = Files.list(queue)) {
                assertEquals(0, files.count());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test void checksUtf8IdLimitsBeforeQueuing() throws Exception {
        List<String> queued = new ArrayList<>();
        var handler = new IngestionLambda(queued::add);
        var row = (ObjectNode) Ingestion.JSON.readTree(replay().lines().findFirst().orElseThrow());
        String runId = "é".repeat(1024);
        String recordId = "é".repeat(512);
        row.put("runId", runId).put("recordId", recordId);
        assertEquals(202, handler.handleRequest(gatewayEvent(row.toString()), null).getStatusCode());

        row.put("runId", runId + "x");
        assertEquals(400, handler.handleRequest(gatewayEvent(row.toString()), null).getStatusCode());
        row.put("runId", runId).put("recordId", recordId + "x");
        assertEquals(400, handler.handleRequest(gatewayEvent(row.toString()), null).getStatusCode());
        assertEquals(1, queued.size());
        var accepted = Ingestion.JSON.readTree(queued.get(0));
        assertEquals(runId, accepted.get("runId").textValue());
        assertEquals(recordId, accepted.get("recordId").textValue());
    }

    private static int post(HttpClient client, URI uri, String type, String body) throws Exception {
        var request = HttpRequest.newBuilder(uri).header("Content-Type", type)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static APIGatewayV2HTTPEvent gatewayEvent(String body) {
        var http = new APIGatewayV2HTTPEvent.RequestContext.Http();
        http.setMethod("POST");
        var context = new APIGatewayV2HTTPEvent.RequestContext();
        context.setHttp(http);
        var event = new APIGatewayV2HTTPEvent();
        event.setRequestContext(context);
        event.setRawPath("/records");
        event.setHeaders(Map.of("content-type", "application/json; charset=utf-8"));
        event.setBody(body);
        return event;
    }

    @Test void lambdaHandlesEncodedRequestsAndQueueFailures() throws Exception {
        var sent = new AtomicReference<String>();
        var handler = new IngestionLambda(sent::set);
        String body = replay().lines().findFirst().orElseThrow();
        var event = gatewayEvent(Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8)));
        event.setIsBase64Encoded(true);
        var reply = handler.handleRequest(event, null);
        assertEquals(202, reply.getStatusCode());
        assertEquals("UNSW-NB15_4.csv:1", Ingestion.JSON.readTree(reply.getBody()).get("recordId").textValue());
        assertEquals(Ingestion.JSON.readTree(body), Ingestion.JSON.readTree(sent.get()));
        event.setBody("invalid base64");
        assertEquals(400, handler.handleRequest(event, null).getStatusCode());
        var unavailable = new IngestionLambda(message -> { throw new IOException("Unavailable"); });
        assertEquals(503, unavailable.handleRequest(gatewayEvent(body), null).getStatusCode());
    }

    @Test void sqsAdapterSendsTheOriginalRecordToTheConfiguredQueue() throws Exception {
        var received = new AtomicReference<String>();
        var digest = MessageDigest.getInstance("MD5");
        HttpServer sqs = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sqs.createContext("/", exchange -> {
            try (exchange) {
                received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String message = Ingestion.JSON.readTree(received.get()).path("MessageBody").textValue();
                // The SQS SDK checks this field in the SendMessage receipt.
                String checksum = HexFormat.of().formatHex(digest.digest(message.getBytes(StandardCharsets.UTF_8)));
                byte[] ack = Ingestion.JSON.createObjectNode().put("MessageId", "test-id")
                        .put("MD5OfMessageBody", checksum).toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/x-amz-json-1.0");
                exchange.sendResponseHeaders(200, ack.length);
                exchange.getResponseBody().write(ack);
            }
        });
        sqs.start();
        String address = "http://127.0.0.1:" + sqs.getAddress().getPort();
        String queueUrl = address + "/123456789012/records";
        try (var client = SqsClient.builder().region(Region.EU_WEST_2).endpointOverride(URI.create(address))
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .httpClientBuilder(UrlConnectionHttpClient.builder()).build()) {
            String body = replay().lines().findFirst().orElseThrow();
            var handler = new IngestionLambda(IngestionLambda.sqsQueue(client, queueUrl));
            assertEquals(202, handler.handleRequest(gatewayEvent(body), null).getStatusCode());
            var request = Ingestion.JSON.readTree(received.get());
            assertEquals(queueUrl, request.path("QueueUrl").textValue());
            assertEquals(Ingestion.JSON.readTree(body), Ingestion.JSON.readTree(request.path("MessageBody").textValue()));
        } finally {
            sqs.stop(0);
        }
    }
}
