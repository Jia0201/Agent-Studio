package io.agentstudio.platform.http;

import com.sun.net.httpserver.Headers;

import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.transport.HttpApi;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Local failure budgets. Only the socket peer is trusted; headers never determine an address. */
final class IngressPolicy {
    private static final List<String> UNIQUE_HEADERS =
            List.of(
                    "Authorization",
                    "Origin",
                    "X-Studio-Request",
                    "X-Studio-Resource-Entry",
                    "Idempotency-Key",
                    "If-Match",
                    "Last-Event-ID",
                    "Content-Length",
                    "Transfer-Encoding");
    static final int MAX_SOURCES = 2048, CLIENT_LIMIT = 32, SOURCE_LIMIT = 128;
    private static final long WINDOW = TimeUnit.SECONDS.toNanos(30);
    private static final long PROBE_INTERVAL = TimeUnit.MILLISECONDS.toNanos(250);

    private enum Family {
        HEALTH,
        LOGIN,
        API,
        MOBILE,
        EXTERNAL,
        INTERNAL,
        V2,
        UNKNOWN,
        MALFORMED
    }

    private record Source(InetAddress peer, Family family) {}

    record Admission(Source source, long client, int status, String error, long retrySeconds) {}

    private static final class Window {
        final long started;
        int failures;
        long probe;
        // Only a digest is kept. Zero means the client has successfully completed a request.
        final LinkedHashMap<Long, Integer> clients = new LinkedHashMap<>(16, .75f, true);

        Window(long now) {
            started = now;
            probe = now;
        }
    }

    private final LinkedHashMap<Source, Window> sources = new LinkedHashMap<>(16, .75f, true);
    private final LongSupplier clock;

    IngressPolicy() {
        this(System::nanoTime);
    }

    IngressPolicy(LongSupplier clock) {
        this.clock = clock;
    }

    static void protect(Headers response) {
        response.set("Cache-Control", "no-store");
        response.set("Pragma", "no-cache");
        response.set("X-Content-Type-Options", "nosniff");
        response.set("Referrer-Policy", "no-referrer");
        response.set("X-Frame-Options", "SAMEORIGIN");
        response.set(
                "Content-Security-Policy",
                "default-src 'none'; base-uri 'none'; frame-ancestors 'self'");
    }

    private static Family family(String path) {
        if (path.equals("/healthz")) return Family.HEALTH;
        if (path.equals("/api/auth/login/password") || path.equals("/api/auth/captcha"))
            return Family.LOGIN;
        if (path.startsWith("/api/mobile/")) return Family.MOBILE;
        if (path.startsWith("/api/")) return Family.API;
        if (path.startsWith("/v2/")) return Family.V2;
        if (path.startsWith("/agent/chat_stream/")) return Family.EXTERNAL;
        if (path.startsWith("/internal/")) return Family.INTERNAL;
        return Family.UNKNOWN;
    }

    private static long fingerprint(String credential) {
        if (credential == null || credential.isEmpty()) return 0;
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(credential.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(digest).getLong();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static long client(Headers headers, Family family) {
        for (String name : UNIQUE_HEADERS) {
            var values = headers.get(name);
            if (values != null && (values.size() != 1 || values.get(0).contains(",")))
                throw new Failure(400, "AMBIGUOUS_HEADER");
        }
        var types = headers.get("Content-Type");
        if (types != null && types.size() != 1) throw new Failure(415, "AMBIGUOUS_CONTENT_TYPE");
        String authorization = headers.getFirst("Authorization");
        String session = HttpApi.cookie(headers, "studio_session");
        String browser = HttpApi.cookie(headers, "studio_browser");
        HttpApi.cookie(headers, "studio_challenge");
        // V2 accepts either bearer or session. Mobile and external channels always use their own
        // bearer even if a browser also carries unrelated platform cookies.
        if (family == Family.V2 && authorization != null && session != null && !session.isEmpty())
            throw new Failure(400, "AMBIGUOUS_AUTHENTICATION");
        return switch (family) {
            case LOGIN -> fingerprint(browser == null ? session : browser);
            case API -> fingerprint(session);
            case MOBILE, EXTERNAL, INTERNAL -> fingerprint(authorization);
            case V2 -> fingerprint(authorization == null ? session : authorization);
            default -> 0;
        };
    }

    Admission admit(InetAddress peer, String path, Headers headers) {
        var family = family(path);
        try {
            long client = client(headers, family);
            return check(new Source(peer, family), client, 0, null);
        } catch (Failure failure) {
            return check(
                    new Source(peer, Family.MALFORMED), 0, failure.status, failure.getMessage());
        }
    }

    private synchronized Admission check(Source source, long client, int status, String error) {
        long now = clock.getAsLong();
        Window window = sources.get(source);
        if (window != null && now - window.started >= WINDOW) {
            sources.remove(source);
            window = null;
        }
        if (window != null) {
            Integer failures = window.clients.get(client);
            if (failures != null && failures >= CLIENT_LIMIT)
                return limited(source, client, WINDOW - (now - window.started));
            // A shared reverse proxy must not be completely locked out by rotating invalid
            // credentials. Leave successful clients alone and admit limited new probes.
            if (window.failures >= SOURCE_LIMIT && (failures == null || failures > 0)) {
                if (now - window.probe < 0) return limited(source, client, window.probe - now);
                window.probe = now + PROBE_INTERVAL;
            }
        }
        return new Admission(source, client, status, error, 0);
    }

    private static Admission limited(Source source, long client, long remaining) {
        return new Admission(
                source,
                client,
                429,
                "RATE_LIMITED",
                1 + TimeUnit.NANOSECONDS.toSeconds(remaining - 1));
    }

    synchronized void finish(Admission request, int status) {
        if (request.source.family == Family.HEALTH || request.status == 429) return;
        boolean failure =
                switch (status) {
                    case 400, 401, 403, 404, 405, 413, 414, 415, 431, 501 -> true;
                    default -> false;
                };
        if (!failure && (status < 200 || status >= 400)) return;
        long now = clock.getAsLong();
        var window = sources.get(request.source);
        if (window == null || now - window.started >= WINDOW) {
            if (!failure) return;
            window = new Window(now);
            sources.put(request.source, window);
            if (sources.size() > MAX_SOURCES) sources.remove(sources.keySet().iterator().next());
        }
        if (failure) {
            window.failures++;
            window.clients.merge(request.client, 1, Integer::sum);
        } else {
            window.clients.put(request.client, 0);
        }
        if (window.clients.size() > 64)
            window.clients.remove(window.clients.keySet().iterator().next());
    }

    synchronized int size() {
        return sources.size();
    }
}
