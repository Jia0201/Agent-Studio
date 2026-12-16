package io.agentstudio.platform.http;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.Headers;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

class IngressPolicyTest {
    private final InetAddress peer = InetAddress.getLoopbackAddress();
    private final AtomicLong nanos = new AtomicLong();
    private final IngressPolicy policy = new IngressPolicy(nanos::get);

    @Test
    void refusesRepeatedCriticalHeadersAndAmbiguousCookieAuthentication() {
        for (String name :
                List.of(
                        "Authorization",
                        "Origin",
                        "X-Studio-Request",
                        "Idempotency-Key",
                        "If-Match",
                        "Last-Event-ID")) {
            var h = new Headers();
            h.add(name, "first");
            h.add(name, "second");
            assertEquals(400, policy.admit(peer, "/api/me", h).status());
        }
        var h = new Headers();
        h.add("Content-Type", "application/json");
        h.add("Content-Type", "text/plain");
        assertEquals(415, policy.admit(peer, "/api/me", h).status());
        h.clear();
        h.set("Authorization", "Bearer first, Bearer second");
        assertEquals(400, policy.admit(peer, "/v2/agents", h).status());
        h.set("Authorization", "Bearer first");
        h.set("Cookie", "studio_session=local");
        assertEquals(400, policy.admit(peer, "/v2/agents", h).status());
        assertEquals(0, policy.admit(peer, "/api/mobile/sample", h).status());
        h.add("Cookie", "studio_session=other");
        assertEquals(400, policy.admit(peer, "/api/me", h).status());
        h.set("Cookie", "studio_browser=id; studio_session=local; studio_browser=other");
        assertEquals(400, policy.admit(peer, "/api/me", h).status());
    }

    @Test
    void failuresFollowSocketAddressEvenAcrossPathsAndExpireWithoutAWorker() throws Exception {
        var h = new Headers();
        for (int i = 0; i < IngressPolicy.CLIENT_LIMIT; i++) {
            h.set("X-Forwarded-For", "synthetic-" + i);
            var request = policy.admit(peer, "/unknown-" + i, h);
            assertEquals(0, request.status());
            policy.finish(request, 404);
        }
        var limited = policy.admit(peer, "/something-else", h);
        assertEquals(429, limited.status());
        assertEquals(30, limited.retrySeconds());
        assertEquals(
                0,
                policy.admit(
                                InetAddress.getByAddress(new byte[] {127, 0, 0, 2}),
                                "/something-else",
                                h)
                        .status());
        assertEquals(0, policy.admit(peer, "/healthz", h).status());
        assertEquals(0, policy.admit(peer, "/api/auth/captcha", h).status());
        nanos.set(TimeUnit.SECONDS.toNanos(30));
        assertEquals(0, policy.admit(peer, "/something-else", h).status());
        assertEquals(0, policy.size());
    }

    @Test
    void sharedPeerRetainsSuccessfulClientsAndLimitsRotatingUnknownCredentials() {
        var h = new Headers();
        String path = "/v2/agents";
        h.set("Authorization", "Bearer working");
        for (int i = 0; i < IngressPolicy.SOURCE_LIMIT; i++) {
            policy.finish(policy.admit(peer, path, h), 200);
            h.set("Authorization", "Bearer unknown-" + i);
            var attempt = policy.admit(peer, path, h);
            assertEquals(0, attempt.status());
            policy.finish(attempt, 401);
            h.set("Authorization", "Bearer working");
        }
        assertEquals(0, policy.admit(peer, path, h).status());
        h.set("Authorization", "Bearer new-one");
        assertEquals(0, policy.admit(peer, path, h).status());
        h.set("Authorization", "Bearer new-two");
        assertEquals(429, policy.admit(peer, path, h).status());
        h.set("Authorization", "Bearer working");
        assertEquals(0, policy.admit(peer, path, h).status());
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(250));
        h.set("Authorization", "Bearer new-two");
        assertEquals(0, policy.admit(peer, path, h).status());
    }

    @Test
    void boundedNumberOfPeersAndNoBudgetUseForNormalStreamsOrServerFailures() throws Exception {
        var h = new Headers();
        for (int status : List.of(200, 204, 304, 409, 429, 500, 503))
            policy.finish(policy.admit(peer, "/api/runs/run/events", h), status);
        assertEquals(0, policy.size());
        for (int i = 0; i < IngressPolicy.MAX_SOURCES + 8; i++) {
            var address = InetAddress.getByAddress(new byte[] {127, 1, (byte) (i >> 8), (byte) i});
            policy.finish(policy.admit(address, "/api/me", h), 403);
        }
        assertEquals(IngressPolicy.MAX_SOURCES, policy.size());
    }

    @Test
    void realListenerRejectsAmbiguityAndInvalidJsonBeforeSaving() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var c = ds.getConnection()) {
            ProjectionFixture.install(c);
        }
        var principals = Map.of("local", new WorkspacePrincipal("tenant", "space", "user"));
        try (var server = new PlatformServer(0, new ConfigurationStore(ds), principals)) {
            server.start();
            var client = HttpClient.newHttpClient();
            URI address = URI.create("http://127.0.0.1:" + server.port() + "/v2/agents");
            var builder =
                    HttpRequest.newBuilder(address)
                            .timeout(Duration.ofSeconds(15))
                            .header("Authorization", "Bearer local")
                            .header("Idempotency-Key", "single-create");
            var bad =
                    client.send(
                            builder.copy().header("Authorization", "Bearer other").GET().build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(400, bad.statusCode());
            assertEquals(
                    "nosniff", bad.headers().firstValue("X-Content-Type-Options").orElseThrow());
            assertEquals("no-referrer", bad.headers().firstValue("Referrer-Policy").orElseThrow());
            assertEquals("no-store", bad.headers().firstValue("Cache-Control").orElseThrow());
            assertTrue(bad.headers().firstValue("Content-Security-Policy").isPresent());
            assertTrue(bad.headers().firstValue("X-Request-ID").isPresent());
            String body = ConfigurationApiTest.DEFINITION;
            for (String type :
                    List.of(
                            "application/jsonp",
                            "application/json,bad",
                            "application/json; charset=utf-16",
                            "application/json; charset=utf-8; charset=utf-8")) {
                var response = post(client, builder, type, body);
                assertEquals(415, response.statusCode(), response.body());
            }
            for (String input :
                    List.of(
                            body.replace(
                                    "\"temperature\":0", "\"temperature\":1,\"temperature\":0"),
                            body + "{}",
                            body + "null")) {
                var response = post(client, builder, "application/json", input);
                assertEquals(400, response.statusCode(), response.body());
                assertTrue(response.body().contains("INVALID_JSON"));
                assertFalse(response.body().contains("temperature"));
            }
            try (var c = ds.getConnection();
                    var statement = c.createStatement();
                    var rows = statement.executeQuery("SELECT COUNT(*) FROM studio_agent_app_view")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
            var saved = post(client, builder, "Application/JSON; Charset=\"UTF-8\"", body);
            assertEquals(201, saved.statusCode(), saved.body());
            assertEquals("no-store", saved.headers().firstValue("Cache-Control").orElseThrow());
        }
    }

    private static HttpResponse<String> post(
            HttpClient client, HttpRequest.Builder builder, String type, String body)
            throws Exception {
        return client.send(
                builder.copy()
                        .header("Content-Type", type)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
