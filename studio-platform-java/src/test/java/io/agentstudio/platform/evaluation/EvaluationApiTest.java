package io.agentstudio.platform.evaluation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.transport.HttpApi;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

class EvaluationApiTest {
    private static final String PREFIX = "/api/eval/v1/";
    private final String token = UUID.randomUUID().toString();
    private final AtomicInteger calls = new AtomicInteger();
    private final HttpClient browser = HttpClient.newHttpClient();
    private HttpServer upstream, proxy;
    private volatile EvaluationApi api;
    private volatile Accounts.Actor actor = actor("member", "member", false);
    private volatile int status = 200;
    private volatile boolean slow;
    private volatile String response = "{\"items\":[]}";
    private volatile String type = "application/json";
    private volatile URI received;
    private volatile Headers headers;
    private volatile byte[] payload;

    private static Accounts.Actor actor(String role, String tenantRole, boolean platformAdmin) {
        return new Accounts.Actor(
                "alice", "space-1", "tenant-1", role, tenantRole, platformAdmin, "", "", "", "");
    }

    @BeforeEach
    void start() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", x -> {
            try (x) {
                calls.incrementAndGet();
                received = x.getRequestURI();
                headers = x.getRequestHeaders();
                payload = x.getRequestBody().readAllBytes();
                if (status == 0) return;
                if (slow) java.util.concurrent.locks.LockSupport.parkNanos(600_000_000L);
                x.getResponseHeaders().set("Set-Cookie", "ignored=1");
                x.getResponseHeaders().set("Content-Type", type);
                x.getResponseHeaders().set("Retry-After", "0");
                x.getResponseHeaders().set("Location", "/redirected");
                byte[] result = response.getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(status, result.length);
                x.getResponseBody().write(result);
            }
        });
        upstream.start();
        api = new EvaluationApi(new EvaluationClient(upstream.getAddress().getPort(), token, 3_000));
        proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", x -> {
            try (x) {
                try {
                    var result = api.handle(x, actor);
                    byte[] out = result.body() instanceof HttpApi.Binary binary
                            ? binary.bytes() : JSON.writeValueAsBytes(result.body());
                    x.sendResponseHeaders(result.status(), out.length);
                    x.getResponseBody().write(out);
                } catch (Failure failure) {
                    x.sendResponseHeaders(failure.status, -1);
                }
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        proxy.start();
    }

    @AfterEach
    void stop() {
        proxy.stop(0);
        upstream.stop(0);
    }

    private HttpRequest.Builder call(String suffix) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + proxy.getAddress().getPort()
                        + PREFIX + suffix))
                .header("Authorization", "Bearer incoming")
                .header("Cookie", "user=test")
                .header("X-Studio-Tenant-Id", "forged")
                .header("X-Studio-Space-Id", "forged")
                .header("X-Studio-User-Id", "forged")
                .header("Content-Type", "application/json");
    }

    private HttpResponse<String> send(HttpRequest.Builder call) throws Exception {
        return browser.send(call.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void invalidOfflineRequestsNeverLeaveThePlatform() throws Exception {
        for (String fields : List.of("\"model\":\"override\"", "\"trials\":0", "\"trials\":\"2\"",
                "\"emit_to_observability\":\"false\"", "\"baseline_target\":{\"runner\":\"trace_replay\"}")) {
            var body = "{\"suite_id\":\"suite-1\"," + fields + "}";
            assertEquals(400, send(call("experiments").POST(HttpRequest.BodyPublishers.ofString(body))).statusCode());
        }
        assertEquals(0, calls.get());
    }

    @Test
    void rejectsModelOverridesOnBothOfflineTargetsBeforeProxying() throws Exception {
        String marker = UUID.randomUUID().toString();
        for (String target : List.of("candidate_target", "baseline_target")) {
            for (String input : List.of("{\"runner\":\"openai_compatible\"}",
                    JSON.createObjectNode().put("runner", "trace_replay").put("api_key", marker).toString(),
                    "{\"runner\":\"local_simulator\",\"base_url\":\"https://example.invalid\"}")) {
                var body = JSON.createObjectNode().put("suite_id", "suite-1").put("baseline_version_id", "v1");
                body.set(target, JSON.readTree(input));
                var result = send(call("experiments").POST(HttpRequest.BodyPublishers.ofString(body.toString())));
                assertEquals(400, result.statusCode());
                assertFalse(result.body().contains(marker));
            }
        }
        assertEquals(0, calls.get());
    }

    @Test
    void newlyGeneratedSuitesNeedExpandedCasesBeforeSaving() throws Exception {
        var body = HttpRequest.BodyPublishers.ofString("""
                {"cases":[{"input":"seed"}],"evaluation_plan":{"seeds":[{"input":"seed"}]}}
                """);
        var result = send(call("suites").header("Idempotency-Key",UUID.randomUUID().toString()).POST(body));
        assertEquals(422,result.statusCode());
        assertEquals(0,calls.get());
    }

    @ParameterizedTest
    @CsvSource({
        "member, member, false", "member, admin, false", "admin, member, false", "admin, admin, false",
        "member, member, true", "member, admin, true", "admin, member, true", "admin, admin, true"
    })
    void credentialsAreServerOnlyAndIdentityIsDerivedFromLiveMembership(
            String role, String tenantRole, boolean platformAdmin) throws Exception {
        actor = actor(role, tenantRole, platformAdmin);
        var result = send(call("suites?application_id=orders"));
        assertEquals(200, result.statusCode());
        assertEquals(response, result.body());
        assertTrue(result.headers().firstValue("Set-Cookie").isEmpty());
        assertTrue(result.headers().firstValue("Location").isEmpty());
        assertEquals("/v1/suites?application_id=orders", received.toString());
        assertTrue(("Bearer " + token).equals(headers.getFirst("Authorization")));
        assertEquals("tenant-1", headers.getFirst("X-Studio-Tenant-Id"));
        assertEquals("space-1", headers.getFirst("X-Studio-Space-Id"));
        assertEquals("alice", headers.getFirst("X-Studio-User-Id"));
        assertNull(headers.getFirst("Cookie"));
        assertNull(headers.getFirst("Origin"));
        assertEquals(1, calls.get());
    }

    @ParameterizedTest
    @CsvSource({", admin", "admin,", "'', member", "member, ''", "unknown, admin", "admin, unknown"})
    void platformAdminCannotBypassMissingOrInvalidMembership(String role, String tenantRole)
            throws Exception {
        actor = actor(role, tenantRole, true);
        assertEquals(403, send(call("suites")).statusCode());
        assertEquals(403, send(call("experiments").POST(HttpRequest.BodyPublishers.ofString("{}")))
                .statusCode());
        assertEquals(0, calls.get());
    }

    @Test
    void membersCannotChooseAWorkspaceAndScopeChangesWithTheSession() throws Exception {
        assertEquals(400, send(call("suites?space_id=other")).statusCode());
        for (String field : List.of("tenantId", "space_id", "workspaceId", "userId")) {
            var body = HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(field, "other")));
            assertEquals(400, send(call("datasets/from-traces").POST(body)).statusCode());
        }
        assertEquals(0, calls.get());
        assertEquals(200, send(call("suites")).statusCode());
        assertEquals("space-1", headers.getFirst("X-Studio-Space-Id"));
        actor = Accounts.actor(Map.of(
                "user_id", "bob", "space_id", "space-2", "tenant_id", "tenant-2",
                "space_role", "member", "tenant_role", "member"), "session-2");
        var body = HttpRequest.BodyPublishers.ofString("{\"trace_ids\":[\"trace_sample_001\"]}");
        status = 201;
        assertEquals(201, send(call("datasets/from-traces")
                .header("Idempotency-Key", "import-2").POST(body)).statusCode());
        assertEquals("tenant-2", headers.getFirst("X-Studio-Tenant-Id"));
        assertEquals("space-2", headers.getFirst("X-Studio-Space-Id"));
        assertEquals("bob", headers.getFirst("X-Studio-User-Id"));
        assertEquals("import-2", headers.getFirst("Idempotency-Key"));
        assertEquals(2, calls.get());
    }

    @Test
    void suiteKeysRevisionsAndReviewerAreControlled() throws Exception {
        var body = HttpRequest.BodyPublishers.ofString("{}");
        var create = call("suites").POST(body);
        assertEquals(400, send(create).statusCode());
        status = 201;
        assertEquals(201, send(create.header("Idempotency-Key", "key1")).statusCode());
        assertEquals("key1", headers.getFirst("Idempotency-Key"));
        var patch = call("suites/s1").method("PATCH", body).header("Idempotency-Key", "key2");
        assertEquals(400, send(patch).statusCode());
        status = 200;
        assertEquals(200, send(patch.header("If-Match", "3")).statusCode());
        assertEquals("3", headers.getFirst("If-Match"));
        assertEquals("key2", headers.getFirst("Idempotency-Key"));
        assertEquals(400, send(patch.header("If-Match", "4")).statusCode());
        assertEquals(400, send(call("reviews").POST(
                HttpRequest.BodyPublishers.ofString("{\"user_id\":\"other\"}"))).statusCode());
        assertEquals(200, send(call("reviews").POST(
                HttpRequest.BodyPublishers.ofString("{\"reviewer\":\"other\",\"score\":0}"))).statusCode());
        JsonNode reviewed = JSON.readTree(payload);
        assertEquals("alice", reviewed.path("reviewer").asText());
        assertEquals(0, reviewed.path("score").asInt(-1));
        assertEquals(3, calls.get());
    }

    @Test
    void restrictsOperationsAndPreservesExportBytes() throws Exception {
        for (String bad : List.of("suites?a=1", "suites?application_id=a&application_id=b",
                "suites?application_id=a%26x", "suites/../export", "suites/%2f/export",
                "suites/x/export?format=other", "admin", "traces", "skills/suites/a/b"))
            assertEquals(400, send(call(bad)).statusCode(), bad);
        assertEquals(405, send(call("suites").DELETE()).statusCode());
        assertEquals(0, calls.get());
        var body = HttpRequest.BodyPublishers.ofString("{}");
        assertEquals(410, send(call("skills/runs").POST(body)).statusCode());
        assertEquals(400, send(call("checks/results").POST(body)).statusCode());
        assertEquals(0, calls.get());
        assertEquals(200, send(call("skills/suites/s1").PUT(body)).statusCode());
        assertEquals(200, send(call("templates/t1/instantiate?application_id=a").POST(body)).statusCode());
        assertEquals(200, send(call("templates/t1/instantiate").POST(
                HttpRequest.BodyPublishers.noBody())).statusCode());
        assertEquals(200, send(call("datasets/from-traces").POST(body)).statusCode());
        type = "text/yaml; charset=utf-8";
        response = "tests: []\n";
        var exported = send(call("suites/s1/export?format=promptfoo_yaml"));
        assertEquals(response, exported.body());
        assertEquals("attachment; filename=promptfoo.yaml",
                exported.headers().firstValue("Content-Disposition").orElseThrow());
    }

    @Test
    void neverRepeatsAnUncertainMutationOrRelaysRemoteErrorText() throws Exception {
        for (int code : List.of(503, 412, 301, 0)) {
            calls.set(0);
            status = code;
            response = "{\"detail\":\"" + token + "\"}";
            var result = send(call("experiments").POST(HttpRequest.BodyPublishers.ofString("{\"suite_id\":\"suite-1\"}")));
            assertEquals(code >= 400 ? code : 502, result.statusCode());
            assertFalse(result.body().contains(token));
            assertEquals(1, calls.get());
            if (code == 503) assertTrue(result.body().contains("EVALUATION_RESULT_UNKNOWN"));
        }
    }

    @Test
    void rejectedServiceIdentityDoesNotSignTheUserOutAndTimeoutDoesNotReplay() throws Exception {
        status = 401;
        assertEquals(503, send(call("suites")).statusCode());
        status = 200;
        slow = true;
        api = new EvaluationApi(new EvaluationClient(upstream.getAddress().getPort(), token, 250));
        assertEquals(504, send(call("experiments")
                .POST(HttpRequest.BodyPublishers.ofString("{\"suite_id\":\"suite-1\"}"))).statusCode());
        assertEquals(2, calls.get());
    }

    @Test
    void failsClosedForUntrustedOriginsOversizedOrAmbiguousReplies() throws Exception {
        for (String origin : List.of("http://127.0.0.1:18118", "http://localhost:18117",
                "http://127.0.0.1:18117/path", "http://example.org"))
            assertThrows(IllegalArgumentException.class, () -> new EvaluationApi(new PlatformConfiguration(Map.of(
                    "STUDIO_EVAL_PROXY_ENABLED", "true", "STUDIO_EVAL_URL", origin,
                    "STUDIO_EVAL_SERVICE_TOKEN", token))));
        assertNotNull(new EvaluationApi(new PlatformConfiguration(Map.of(
                "STUDIO_EVAL_PROXY_ENABLED", "true", "STUDIO_EVAL_URL", "http://127.0.0.1:18117",
                "STUDIO_EVAL_SERVICE_TOKEN", token))));
        response = "{\"a\":1,\"a\":2}";
        assertEquals(502, send(call("suites")).statusCode());
        response = "{\"a\":\"" + token + "\"}";
        assertEquals(502, send(call("suites")).statusCode());
        response = " ".repeat(8 * 1024 * 1024 + 1);
        assertEquals(502, send(call("suites")).statusCode());
    }
}
