package ids.replay;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;

class AwsTrafficReplayTest {
    private final AwsSessionCredentials session = AwsSessionCredentials.create("test", "local", "session");

    @Test
    void signsForLondonAndKeepsTheSessionToken() {
        var uri = URI.create("https://example.execute-api.eu-west-2.amazonaws.com/records");
        var post = AwsTrafficReplay.request(uri, "{}", session);
        assertEquals("POST", post.method());
        assertEquals(uri, post.uri());
        assertEquals(2, post.bodyPublisher().orElseThrow().contentLength());
        assertEquals("session", post.headers().firstValue("X-Amz-Security-Token").orElseThrow());
        assertTrue(post.headers().firstValue("Authorization").orElseThrow()
                .contains("/eu-west-2/execute-api/aws4_request"));
    }

    @Test
    void refusesUnsignedDestinations() {
        for (String url : new String[]{
                "http://example.execute-api.eu-west-2.amazonaws.com/records",
                "https://example.execute-api.eu-west-2.amazonaws.com.other.com/records",
                "https://example.execute-api.eu-west-2.amazonaws.com/records?other=true"}) {
            assertThrows(IllegalArgumentException.class, () -> AwsTrafficReplay.request(URI.create(url), "{}", session));
        }
    }
}
