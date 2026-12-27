package ids.replay;

import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.regex.Pattern;

/** Sends the same CSV rows as TrafficReplay, signing each POST for API Gateway. */
public final class AwsTrafficReplay {
    private static final Pattern ENDPOINT = Pattern.compile(
            "https://[a-z0-9]+\\.execute-api\\.([a-z0-9-]+)\\.amazonaws\\.com/records");
    private static final AwsV4HttpSigner SIGNER = AwsV4HttpSigner.create();
    private static final Set<String> MANAGED = Set.of("host", "content-length");

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            throw new IllegalArgumentException("Expected CSV file, run ID, row limit, rate and records_endpoint");
        }
        region(URI.create(args[4]));
        int result;
        try (var credentials = DefaultCredentialsProvider.builder().build()) {
            result = TrafficReplay.replay(args, (uri, body) -> request(uri, body, credentials.resolveCredentials()));
        }
        System.exit(result);
    }

    private static String region(URI uri) {
        var match = ENDPOINT.matcher(uri.toString());
        if (!match.matches()) throw new IllegalArgumentException("Use the HTTPS records_endpoint from Terraform");
        return match.group(1);
    }

    static HttpRequest request(URI uri, String body, AwsCredentials credentials) {
        String region = region(uri);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        var post = SdkHttpRequest.builder().uri(uri).method(SdkHttpMethod.POST)
                .putHeader("Content-Type", "application/json").build();
        var signed = SIGNER.sign(s -> s.identity(credentials).request(post)
                .payload(ContentStreamProvider.fromByteArray(bytes))
                .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, "execute-api")
                .putProperty(AwsV4HttpSigner.REGION_NAME, region));
        var builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes));
        signed.request().headers().forEach((name, values) -> {
            if (!MANAGED.contains(name.toLowerCase(java.util.Locale.ROOT))) {
                values.forEach(value -> builder.header(name, value));
            }
        });
        return builder.build();
    }
}
