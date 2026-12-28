package ids.results;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BrowserAccessTest {
    private static final String CODE = "a7".repeat(32);
    private static final Instant END = Instant.parse("2027-01-01T12:00:00Z");

    private BrowserAccess at(Instant time) throws Exception {
        var hash = MessageDigest.getInstance("SHA-256").digest(CODE.getBytes(StandardCharsets.US_ASCII));
        return new BrowserAccess(HexFormat.of().formatHex(hash), END, Clock.fixed(time, ZoneOffset.UTC));
    }

    private boolean allowed(BrowserAccess app, String route, String... cookies) {
        return Boolean.TRUE.equals(app.handleRequest(Map.of("type", "REQUEST", "routeKey", route,
                "cookies", List.of(cookies))).get("isAuthorized"));
    }

    @Test void loginAndAuthorizerUseTheSameDeadline() throws Exception {
        var app = at(END.minusSeconds(60));
        String input = "code=" + CODE;
        var reply = app.handleRequest(Map.of("routeKey", "POST /login", "body", input));
        assertEquals(303, reply.get("statusCode"));
        assertEquals(reply, app.handleRequest(Map.of("routeKey", "POST /login", "isBase64Encoded", true,
                "body", Base64.getEncoder().encodeToString(input.getBytes(StandardCharsets.US_ASCII)))));
        assertEquals(List.of("__Host-ug31=" + CODE + "; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=60"), reply.get("cookies"));
        String cookie = "__Host-ug31=" + CODE;
        assertTrue(allowed(app, "GET /", cookie));
        assertTrue(allowed(app, "GET /dashboard.css", "other=value; " + cookie));
        assertFalse(allowed(app, "POST /records", cookie));
        assertFalse(allowed(app, "GET /runs/example/results", cookie));
        assertFalse(allowed(app, "GET /", cookie, cookie));
        assertFalse(allowed(at(END), "GET /", cookie));
        assertEquals(403, at(END).handleRequest(Map.of("routeKey", "POST /login", "body", input)).get("statusCode"));
    }

    @Test void anonymousAndIncorrectRequestsCannotReadResults() throws Exception {
        var app = at(END.minusSeconds(20));
        var login = app.handleRequest(Map.of("routeKey", "GET /login"));
        assertEquals(200, login.get("statusCode"));
        assertTrue(login.get("body").toString().contains("method=\"post\""));
        assertFalse(login.toString().contains(CODE));
        assertFalse(allowed(app, "GET /"));
        assertFalse(allowed(app, "GET /", "__Host-ug31=" + "0".repeat(64)));
        for (String bad : List.of("code=", "code=bad", "code=" + CODE + "&code=bad", "code=" + "1".repeat(64))) {
            var response = app.handleRequest(Map.of("routeKey", "POST /login", "body", bad));
            assertEquals(403, response.get("statusCode"));
            assertFalse(response.containsKey("cookies"));
            assertFalse(response.toString().contains(CODE));
        }
    }
}
