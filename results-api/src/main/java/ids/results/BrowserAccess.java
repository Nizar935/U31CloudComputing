package ids.results;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The login form and the HTTP API request authorizer share the same session deadline. */
public final class BrowserAccess {
    private static final String COOKIE = "__Host-ug31=";
    private static final Set<String> READ = Set.of("GET /", "GET /dashboard.css");
    private final byte[] digest;
    private final Instant expires;
    private final Clock clock;

    public BrowserAccess() {
        this(System.getenv("CODE_SHA256"), Instant.parse(System.getenv("EXPIRES_AT")), Clock.systemUTC());
    }

    BrowserAccess(String hash, Instant expires, Clock clock) {
        this.digest = HexFormat.of().parseHex(hash);
        this.expires = expires;
        this.clock = clock;
    }

    public Map<String, Object> handleRequest(Map<String, Object> event) {
        String route = String.valueOf(event.get("routeKey"));
        long remaining = expires.getEpochSecond() - clock.instant().getEpochSecond();
        if ("REQUEST".equals(event.get("type"))) {
            return Map.of("isAuthorized", remaining > 0 && allowed(route, event) && validCookie(event));
        }
        if (remaining <= 0) return page(403, "This session has ended.", false);
        if ("GET /login".equals(route)) return page(200, "Enter the access code for this test session.", true);
        if (!"POST /login".equals(route)) return page(404, "Page unavailable.", false);

        String body = String.valueOf(event.get("body"));
        if (body.length() <= 128 && Boolean.TRUE.equals(event.get("isBase64Encoded"))) {
            try {
                body = new String(Base64.getDecoder().decode(body), StandardCharsets.US_ASCII);
            } catch (IllegalArgumentException invalid) {
                body = "";
            }
        }
        if (!body.startsWith("code=") || !matches(body.substring(5))) {
            return page(403, "That code didn't work. Check the code and try again.", true);
        }
        String cookie = COOKIE + body.substring(5) + "; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=" + remaining;
        return Map.of("statusCode", 303, "headers", Map.of("location", "/", "cache-control", "no-store"),
                "cookies", List.of(cookie), "body", "");
    }

    private boolean allowed(String route, Map<String, Object> event) {
        if (READ.contains(route)) return true;
        String origin = System.getenv("REPLAY_ORIGIN");
        if (origin == null || origin.isBlank()) return false;
        if ("GET /replay".equals(route)) return true;
        return "POST /replay".equals(route) && event.get("headers") instanceof Map<?, ?> headers
                && origin.equals(headers.get("origin"));
    }

    private boolean validCookie(Map<String, Object> event) {
        if (!(event.get("cookies") instanceof List<?> cookies)) return false;
        String code = null;
        for (Object value : cookies) {
            for (String pair : value.toString().split("[;,]")) {
                String part = pair.trim();
                if (!part.startsWith(COOKIE)) continue;
                if (code != null) return false;
                code = part.substring(COOKIE.length());
            }
        }
        return code != null && matches(code);
    }

    private boolean matches(String code) {
        if (!code.matches("[0-9a-f]{64}")) return false;
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            return MessageDigest.isEqual(digest, sha.digest(code.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static Map<String, Object> page(int status, String message, boolean showForm) {
        String form = showForm ? """
                <form action="/login" method="post">
                <label for="code">Access code</label>
                <input id="code" name="code" type="password" autocomplete="off" required maxlength="64" autofocus>
                <button>Open dashboard</button></form>
                """ : "";
        String html = """
                <!doctype html><html lang="en"><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Analyst sign-in · UG-31</title>
                <style>
                body{margin:0;background:#f4f6f3;color:#193431;font:1rem/1.5 "Segoe UI",sans-serif}
                header{background:#163632;color:white;padding:1rem 6vw;font-weight:600}
                main{max-width:24rem;margin:10vh auto;padding:2rem;background:white;border:1px solid #d7e3de;border-radius:1rem}
                h1{margin:0;font-size:1.7rem}label{font-weight:600}
                input,button{width:100%%;box-sizing:border-box;border:1px solid #75968c;padding:.8rem;font:inherit;border-radius:.45rem}
                input{margin:.4rem 0 1rem}button{background:#116357;color:white;cursor:pointer;font-weight:600}
                </style><header>UG-31 &nbsp; / &nbsp; Cloud IDS</header>
                <main><h1>Analyst dashboard</h1><p role="status">%s</p>%s</main></html>
                """.formatted(message, form);
        return Map.of("statusCode", status, "body", html, "headers", Map.of(
                "content-type", "text/html; charset=utf-8", "cache-control", "no-store",
                "content-security-policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
                "referrer-policy", "no-referrer", "x-content-type-options", "nosniff"));
    }
}
