package io.agentstudio.platform.observability;

import static org.junit.jupiter.api.Assertions.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class ObservabilityApiTest {
    private static final String BASE = "/api/observability";
    private static final URI TRACES = URI.create(BASE + "/v1/traces");
    private static final String KEY = "not-a-credential-interop-test-vector";
    private static final Accounts.Actor ADMIN = actor("admin", "member");
    private static final Accounts.Actor MEMBER = actor("member", "member");

    private static Accounts.Actor actor(String spaceRole, String tenantRole) {
        return new Accounts.Actor(
                "user-03",
                "space-02",
                "tenant-01",
                spaceRole,
                tenantRole,
                false,
                "never-forward",
                "test",
                "",
                "");
    }

    private static PlatformConfiguration config(String origin) {
        return new PlatformConfiguration(
                Map.of(
                        "STUDIO_OBS_PROXY_ENABLED", "true",
                        "STUDIO_OBS_URL", origin,
                        "STUDIO_OBS_PROXY_SECRET", KEY));
    }

    @Test
    void sharedSigningVectorMatchesRawEncodedQueryAndScope() throws Exception {
        JsonNode fixture =
                ConfigurationStore.JSON.readTree(
                        Files.readString(
                                Path.of("../studio-contracts/fixtures/observability-proxy.json")));
        var config = config("http://127.0.0.1:8080/");
        var client = new ObservabilityClient(config);
        var scope =
                new WorkspacePrincipal(
                        fixture.path("tenantId").asText(),
                        fixture.path("workspaceId").asText(),
                        fixture.path("subjectId").asText());
        String query = fixture.path("query").asText();
        var route =
                ObservabilityApi.route(
                        URI.create(BASE + fixture.path("path").asText() + "?" + query));
        var signed =
                client.sign(
                        route,
                        scope,
                        fixture.path("timestamp").asLong(),
                        UUID.fromString(fixture.path("nonce").asText()));
        assertEquals("GET", signed.method());
        assertEquals(query, signed.uri().getRawQuery());
        assertEquals(
                fixture.path("signature").asText(),
                signed.headers().firstValue("X-Studio-Signature").orElseThrow());
        assertThrows(
                Failure.class,
                () ->
                        client.sign(
                                URI.create("//other.invalid/v1/traces"),
                                scope,
                                1,
                                UUID.randomUUID()));
    }

    @Test
    void optInRequiresPinnedOriginsAndStrongServiceKeys() {
        var disabled = new ObservabilityApi(new PlatformConfiguration(Map.of()));
        assertNull(disabled.read("GET", URI.create("/api/providers"), ADMIN));
        assertEquals(
                503, assertThrows(Failure.class, () -> disabled.read("GET", TRACES, ADMIN)).status);
        for (String invalid :
                List.of(
                        "http://127.0.0.1:0",
                        "http://127.0.0.1:80/path",
                        "http://127.0.0.1?url=yes",
                        "http://127.0.0.1#fragment",
                        "http://user@127.0.0.1",
                        "https://unapproved.invalid"))
            assertThrows(
                    IllegalArgumentException.class, () -> new ObservabilityApi(config(invalid)));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ObservabilityApi(
                                new PlatformConfiguration(
                                        Map.of(
                                                "STUDIO_OBS_PROXY_ENABLED",
                                                "true",
                                                "STUDIO_OBS_URL",
                                                "http://127.0.0.1",
                                                "STUDIO_OBS_PROXY_SECRET",
                                                "short"))));
        String remote = "https://observability.invalid";
        var approved = new PlatformConfiguration(Map.of("STUDIO_TRUSTED_OBS_ORIGIN", remote));
        assertEquals(URI.create(remote), approved.origins().observability(URI.create(remote)));
        String cleartext = "http://observability.invalid";
        var insecure = new PlatformConfiguration(Map.of("STUDIO_TRUSTED_OBS_ORIGIN", cleartext));
        assertThrows(
                IllegalArgumentException.class,
                () -> insecure.origins().observability(URI.create(cleartext)));
    }

    @Test
    void onlyActiveMembershipsMayReadTheExplicitAllowlist() {
        var api = new ObservabilityApi(config("http://127.0.0.1:8080"));
        for (var invalid : List.of(actor("admin", null), actor("", "admin"), actor("guest", "member"))) {
            assertEquals(403, assertThrows(Failure.class, () -> api.read("GET", TRACES, invalid)).status);
        }
        assertEquals(
                405, assertThrows(Failure.class, () -> api.read("POST", TRACES, MEMBER)).status);
        for (String path :
                List.of(
                        "/v1/agents?q=support&limit=12&offset=0",
                        "/v1/calls?agent_id=abc&offset=12&limit=12&status=ok",
                        "/v1/traces",
                        "/v1/traces/id-1",
                        "/v1/traces/id_1/signals?after=0&limit=500",
                        "/v1/runs/run%3A123",
                        "/v1/pipeline/status",
                        "/v1/metrics/overview",
                        "/v1/config/otlp-snippets",
                        "/v1/evaluations?trace_id=id&experiment_id=run",
                        "/v1/anomalies?severity=warning&limit=10"))
            assertEquals(
                    URI.create(path).getPath(),
                    ObservabilityApi.route(URI.create(BASE + path)).getPath());
        for (String path :
                List.of(
                        "/v1/agents?workspace_id=other",
                        "/v1/agents?include=turns",
                        "/v1/calls?tenant_id=other",
                        "/v1/calls?agent_id=a&agent_id=b",
                        "/v1/alerts",
                        "/v1/alerts/notifications",
                        "/v1/sync/platform-session",
                        "/v1/traces/..",
                        "/v1/traces/%2e%2e/signals",
                        "/v1/traces/id%2Fother",
                        "/v1/traces/id%252Fother",
                        "/v1/traces?id=1",
                        "/v1/traces?tenant_id=elsewhere",
                        "/v1/traces?q=1&q=2",
                        "/v1/runs/id?workspace_id=elsewhere",
                        "/v1/metrics/overview?redirect=1",
                        "//other.invalid/v1/traces"))
            assertThrows(
                    Failure.class, () -> ObservabilityApi.route(URI.create(BASE + path)), path);
    }

    @Test
    void membersReadCurrentWorkspaceOverviewAndTracesWithoutElevatedPrivileges() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        server.createContext("/v1/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                var incoming = exchange.getRequestHeaders();
                var headers = exchange.getResponseHeaders();
                headers.set("Content-Type", "application/json");
                headers.set("X-Studio-Tenant", incoming.getFirst("X-Studio-Tenant"));
                headers.set("X-Studio-Workspace", incoming.getFirst("X-Studio-Workspace"));
                headers.set("X-Studio-Read-Only", "1");
                var bytes = "{\"total\":1}".getBytes(UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var api = new ObservabilityApi(config("http://127.0.0.1:" + server.getAddress().getPort()));
            var overview = URI.create(BASE + "/v1/metrics/overview");
            for (var actor : List.of(MEMBER, ADMIN, actor("member", "admin"), actor("admin", "admin"))) {
                assertEquals(200, api.read("GET", overview, actor).status());
                assertEquals(200, api.read("GET", TRACES, actor).status());
            }
            for (String key : List.of("tenant_id", "workspace_id", "user_id")) {
                var forged = URI.create(TRACES + "?" + key + "=other");
                assertEquals(400, assertThrows(Failure.class, () -> api.read("GET", forged, MEMBER)).status);
            }
            assertEquals(8, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void localUpstreamChecksScopeRedirectsAndResponseBoundaries() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var seen = new AtomicReference<Headers>();
        var calls = new AtomicInteger();
        server.createContext(
                "/v1/traces",
                exchange -> {
                    try (exchange) {
                        calls.incrementAndGet();
                        seen.set(exchange.getRequestHeaders());
                        String mode = exchange.getRequestURI().getRawQuery();
                        var headers = exchange.getResponseHeaders();
                        headers.set("Content-Type", "application/json");
                        if (!"q=sqlite".equals(mode)) {
                            headers.set("X-Studio-Tenant", "tenant-01");
                            headers.set(
                                    "X-Studio-Workspace",
                                    "q=other".equals(mode) ? "wrong" : "space-02");
                            headers.set("X-Studio-Read-Only", "1");
                        }
                        if ("q=duplicate".equals(mode)) headers.add("X-Studio-Workspace", "wrong");
                        if ("q=redirect".equals(mode)) headers.set("Location", "/v1/traces");
                        int code =
                                "q=redirect".equals(mode)
                                        ? 302
                                        : "q=absent".equals(mode) ? 404 : 200;
                        String body = "q=malformed".equals(mode) ? "{} {}" : "{\"total\":3}";
                        byte[] bytes = body.getBytes(UTF_8);
                        exchange.sendResponseHeaders(code, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
        server.start();
        try {
            var api =
                    new ObservabilityApi(
                            config("http://127.0.0.1:" + server.getAddress().getPort()));
            var body = (JsonNode) api.read("GET", TRACES, MEMBER).body();
            assertEquals(3, body.path("total").asInt());
            var request = seen.get();
            assertEquals("tenant-01", request.getFirst("X-Studio-Tenant"));
            assertEquals("space-02", request.getFirst("X-Studio-Workspace"));
            assertEquals("user-03", request.getFirst("X-Studio-Subject"));
            assertNull(request.getFirst("Cookie"));
            assertNull(request.getFirst("Authorization"));
            assertTrue(request.getFirst("X-Studio-Signature").matches("[0-9a-f]{64}"));
            assertEquals(200, api.read("GET", TRACES, actor("member", "admin")).status());
            assertNotEquals(
                    request.getFirst("X-Studio-Nonce"), seen.get().getFirst("X-Studio-Nonce"));
            for (String mode :
                    List.of("other", "duplicate", "sqlite", "malformed", "redirect", "absent")) {
                var uri = URI.create(TRACES + "?q=" + mode);
                assertEquals(
                        mode.equals("absent") ? 404 : 502,
                        assertThrows(Failure.class, () -> api.read("GET", uri, MEMBER)).status,
                        mode);
            }
            assertEquals(8, calls.get(), "No redirect or replay");
        } finally {
            server.stop(0);
        }
    }
}
