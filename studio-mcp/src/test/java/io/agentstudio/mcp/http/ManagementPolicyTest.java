package io.agentstudio.mcp.http;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.mcp.gateway.Gateway;
import io.agentstudio.mcp.identity.ResourceTestScope;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

class ManagementPolicyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String POLICY = "/internal/v1/management/policy";
    private final HttpClient client = HttpClient.newHttpClient();
    private final String platform = UUID.randomUUID().toString();
    private final Gateway.Scope scope = new Gateway.Scope("tenant", "workspace", "app");
    @TempDir Path dir;

    private HttpRequest.Builder request(McpService service, String path, String token) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + service.port() + path))
                .timeout(Duration.ofSeconds(5));
        if (token != null) builder.header("Authorization", "Bearer " + token);
        return builder;
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void onlyPlatformCanReadPolicyAndExistingManagementRoutesRemainPostOnly() throws Exception {
        String admin = UUID.randomUUID().toString(), consumer = UUID.randomUUID().toString();
        var principals = List.of(
                new McpService.Principal(admin, "admin", scope),
                new McpService.Principal(consumer, "consumer", scope));
        var gateway = new Gateway(Set.of(), Duration.ofSeconds(30), dir.resolve("operations"));
        try (var service = new McpService(0, gateway, principals, dir.resolve("service"))) {
            service.start();
            assertEquals(401, send(request(service, POLICY, platform)).statusCode());
            service.platformIdentity(platform, Map.of());
            var issuer = new ServiceCapabilities(platform);
            var testing = new ResourceTestScope(
                    "tenant", "workspace", "actor", "resource", "1", "management-test");
            var tokens = List.of(admin, consumer, issuer.issue(scope, "conn", "1"),
                    issuer.issueTest(testing, "a".repeat(64)));
            assertEquals(401, send(request(service, POLICY, null)).statusCode());
            for (String token : tokens) {
                var denied = send(request(service, POLICY, token));
                assertEquals(401, denied.statusCode());
                assertFalse(denied.body().contains("endpoints"));
            }
            for (String method : List.of("POST", "PUT", "DELETE", "PATCH", "HEAD")) {
                var denied = send(request(service, POLICY, platform)
                        .method(method, HttpRequest.BodyPublishers.noBody()));
                assertEquals(405, denied.statusCode());
                assertEquals("GET", denied.headers().firstValue("Allow").orElseThrow());
            }
            assertEquals(400, send(request(service, POLICY + "?extra=1", platform)).statusCode());
            assertEquals(400, send(request(service, POLICY, platform)
                    .method("GET", HttpRequest.BodyPublishers.ofString("{}"))).statusCode());
            assertEquals(405, send(request(service, "/internal/v1/management/discover", platform))
                    .statusCode());
            var response = send(request(service, POLICY, platform));
            assertEquals(200, response.statusCode());
            var snapshot = JSON.readTree(response.body());
            assertEquals(service.port(), snapshot.at("/listener/port").asInt());
            assertEquals("loopback", snapshot.at("/listener/bindScope").asText());
            assertEquals(30000, snapshot.at("/limits/timeoutMs").asInt());
            assertEquals(JSON.createArrayNode(), snapshot.get("endpoints"));
        }
    }

    @Test
    void platformCanOnlyChangeTheSharedBudgetAndStaleWritesAreRejected() throws Exception {
        String path = "/internal/v1/management/rate-limit";
        var gateway = new Gateway(Set.of(), Duration.ofSeconds(10), dir.resolve("operations"));
        try (var service = new McpService(0, gateway, List.of(), dir.resolve("service"))
                .platformIdentity(platform, Map.of())) {
            service.start();
            var fixtures = JSON.readTree(java.nio.file.Files.readAllBytes(
                    Path.of("../studio-contracts/fixtures/mcp-gateway-policy.json")));
            var update = HttpRequest.BodyPublishers.ofString(fixtures.at("/updates/0").toString());
            assertEquals(401, send(request(service, path, null).PUT(update)).statusCode());
            assertEquals(405, send(request(service, path, platform)).statusCode());
            for (var invalid : fixtures.path("invalidUpdates")) {
                var req = request(service, path, platform).header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(invalid.toString()));
                assertEquals(400, send(req).statusCode());
            }
            var req = request(service, path, platform).header("Content-Type", "application/json").PUT(update);
            assertEquals(200, send(req).statusCode());
            assertEquals(409, send(req).statusCode());
            var snapshot = JSON.readTree(send(request(service, POLICY, platform)).body());
            assertTrue(snapshot.at("/rateLimit/enabled").asBoolean());
            assertEquals(50, snapshot.at("/rateLimit/requestsPerSecond").asInt());
            assertEquals(1, snapshot.at("/rateLimit/revision").asInt());
        }
    }

    @Test
    void failsClosedIfAnOriginIncludesALocalInterfaceIdentifier() throws Exception {
        var local = URI.create("https://[fe80::1%25en0]/mcp");
        var gateway = new Gateway(Set.of(local), Duration.ofMillis(5000), dir.resolve("operations"));
        try (var service = new McpService(0, gateway, List.of(), dir.resolve("service"))
                .platformIdentity(platform, Map.of())) {
            service.start();
            var response = send(request(service, POLICY, platform));
            assertEquals(503, response.statusCode());
            assertTrue(JSON.readTree(response.body()).equals(
                    JSON.createObjectNode().put("error", "MCP_POLICY_UNAVAILABLE")));
        }
    }

    @Test
    void reportsOnlyLiveGrantsWithMaskedPathsAndNeverContactsUpstream() throws Exception {
        try (var upstream = new ManagementCallsTest.Upstream()) {
            var endpoint = upstream.endpoint();
            var origin = URI.create("https://origin.example");
            var first = URI.create("https://example.org:8443/tenant/" + UUID.randomUUID());
            var second = URI.create("https://example.org:8443/%6Dcp");
            var unlisted = URI.create("https://unlisted.example/mcp");
            var credential = new Gateway.CredentialGrant(scope, first, "OPERATOR_REF");
            var gateway = new Gateway(
                    Set.of(origin, endpoint, second, first), Duration.ofMillis(2468),
                    Map.of(credential, UUID.randomUUID().toString()), dir.resolve("operations"));
            var policies = Map.of(
                    first, Set.of("z_read"),
                    second, Set.of("a_read"),
                    endpoint, Set.of("z-tool", "get.item", "invalid/name", "9bad", "x".repeat(81)),
                    unlisted, Set.of("ignored"));
            try (var service = new McpService(0, gateway, List.of(), dir.resolve("service"))
                    .platformIdentity(platform, policies)
                    .httpToolPolicies(Set.of("a".repeat(64), "b".repeat(64)))) {
                service.start();
                var response = send(request(service, POLICY, platform));
                assertEquals(200, response.statusCode());
                assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
                var expected = JSON.readTree("""
                        {
                          "listener": {"port":%d,"bindScope":"loopback","maxThreads":16,
                            "maxConnections":64,"connectionTimeoutMs":10000},
                          "rateLimit": {"enabled":false,"revision":0,"requestsPerSecond":0},
                          "limits": {"timeoutMs":2468,"maxResponseBytes":1048576,"maxCatalogTools":128},
                          "access": {
                            "exactEndpointMatch":true,"httpsOnlyWithLoopbackException":true,
                            "followRedirects":false,"platformAuthentication":true,
                            "readOnlyApprovalRequired":true,"scopedBindings":true
                          },
                          "endpoints": [
                            {"endpoint":"%s","tools":["get.item","z-tool"]},
                            {"endpoint":"https://example.org:8443/***","tools":["a_read"]},
                            {"endpoint":"https://example.org:8443/***","tools":["z_read"]},
                            {"endpoint":"https://origin.example","tools":[]}
                          ],
                          "approvedHttpToolCount":2
                        }
                        """.formatted(service.port(), endpoint));
                // A failure must not echo the raw response or any synthetic credentials.
                assertTrue(expected.equals(JSON.readTree(response.body())));
                service.httpToolPolicies(Set.of());
                var refreshed = JSON.readTree(send(request(service, POLICY, platform)).body());
                assertEquals(0, refreshed.path("approvedHttpToolCount").asInt(-1));
                assertEquals(0, upstream.requests.get());
            }
        }
    }
}
