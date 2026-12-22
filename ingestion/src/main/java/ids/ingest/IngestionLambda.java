package ids.ingest;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

public final class IngestionLambda implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {
    private final Ingestion ingestion;

    public IngestionLambda() {
        String url = System.getenv("QUEUE_URL");
        if (url == null || url.isBlank()) throw new IllegalStateException("Set QUEUE_URL to the standard SQS queue URL");
        SqsClient sqs = SqsClient.builder().httpClientBuilder(UrlConnectionHttpClient.builder()).build();
        ingestion = new Ingestion(sqsQueue(sqs, url));
    }

    IngestionLambda(Ingestion.Queue queue) {
        ingestion = new Ingestion(queue);
    }

    static Ingestion.Queue sqsQueue(SqsClient client, String url) {
        return message -> {
            try {
                client.sendMessage(request -> request.queueUrl(url).messageBody(message));
            } catch (SdkException e) {
                throw new IOException("SQS did not confirm the send", e);
            }
        };
    }

    @Override
    public APIGatewayV2HTTPResponse handleRequest(APIGatewayV2HTTPEvent event, Context context) {
        var http = event.getRequestContext().getHttp();
        Map<String, String> headers = event.getHeaders();
        String type = headers == null ? null : headers.get("content-type");
        Ingestion.Reply reply = Ingestion.checkRoute(http.getMethod(), event.getRawPath(), type);
        if (reply == null) reply = readBody(event);
        return APIGatewayV2HTTPResponse.builder()
                .withStatusCode(reply.status())
                .withHeaders(reply.status() == 405
                        ? Map.of("content-type", "application/json", "allow", "POST")
                        : Map.of("content-type", "application/json"))
                .withBody(reply.body()).build();
    }

    private Ingestion.Reply readBody(APIGatewayV2HTTPEvent event) {
        String body = event.getBody();
        if (body == null) return Ingestion.error(400, "Missing request body");
        if (event.getIsBase64Encoded()) {
            if (body.length() > 4 * ((Ingestion.MAX_BODY_BYTES + 2) / 3)) return Ingestion.error(413, "Record exceeds 64 KiB");
            try {
                return ingestion.accept(Base64.getDecoder().decode(body));
            } catch (IllegalArgumentException e) {
                return Ingestion.error(400, "Invalid base64 body");
            }
        }
        if (body.length() > Ingestion.MAX_BODY_BYTES) return Ingestion.error(413, "Record exceeds 64 KiB");
        return ingestion.accept(body.getBytes(StandardCharsets.UTF_8));
    }
}
