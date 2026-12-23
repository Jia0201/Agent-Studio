package io.agentstudio.platform.bootstrap;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

class ContextCompactionApiTest {
    private static final String ORIGIN = "http://127.0.0.1:5180";
    private static final String PATH = "/api/settings/hooks/context-compaction";
    private static final String CONTROL = "/internal/isolated/api/v1/hooks/context-compaction";
    private static final String UPDATE = """
            {"enabled":false,"revision":0}""";
    private static final String CURRENT = """
            {"enabled":true,"revision":0,"records":[]}""";
    private static final String SAVED = """
            {"enabled":false,"revision":1,"records":[{"id":"1","runtime":"pi","sessionId":"session-1",
             "runId":"run-1","status":"succeeded","triggeredAt":"2026-12-22T08:01:00Z",
             "finishedAt":"2026-12-22T08:01:01.500Z"}]}""";

    private final HttpClient client = HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    private URI base;
    private volatile String response = CURRENT;
    private volatile int status = 200;

    @Test
    void productionRouteEnforcesAdminScopeRevisionAndResponseContract() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        var db = new Jdbc(ds);
        var store = new ConfigurationStore(ds);
        var gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new CopyOnWriteArrayList<String>();
        var token = UUID.randomUUID().toString();
        try (var connection = ds.getConnection(); var sql = connection.createStatement()) {
            ProjectionFixture.install(connection);
            sql.execute(io.agentstudio.platform.persistence.H2Json.INSTALL);
            var accounts = new Accounts(db, true);
            var password = UUID.randomUUID().toString() + "-Aa1";
            var admin = accounts.bootstrap("19900000001", password, "测试管理员");
            var owner = String.join("/", admin.get("tenantId"), admin.get("workspaceId"), admin.get("userId"));
            gateway.createContext("/", x -> {
                try (x) {
                    var headers = x.getRequestHeaders();
                    boolean scoped = CONTROL.equals(x.getRequestURI().toString())
                            && List.of(owner).equals(headers.get("X-Studio-Owner"))
                            && List.of("Bearer " + token).equals(headers.get("Authorization"))
                            && !headers.containsKey("Cookie");
                    requests.add(scoped ? x.getRequestMethod() + ":" + new String(x.getRequestBody().readAllBytes(), UTF_8)
                            : "invalid-scope");
                    byte[] payload = response.getBytes(UTF_8);
                    x.sendResponseHeaders(status, payload.length);
                    x.getResponseBody().write(payload);
                }
            });
            gateway.start();
            var control = URI.create("http://127.0.0.1:" + gateway.getAddress().getPort());
            var config = new PlatformConfiguration(Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution"));
            var official = new OfficialServiceClient(control, token, JSON.createArrayNode(), 4, config.origins());
            var links = new ExecutionLinks(ds, store, null, official);
            try (var modules = WorkbenchModules.create(accounts, new Resources(db, new byte[32], Set.of()),
                    Set.of(ORIGIN), false, store, links, null, null, null, config);
                 var server = new PlatformServer(0, store, Map.of(), links, modules.api())) {
                server.start();
                base = URI.create("http://127.0.0.1:" + server.port());
                call("GET", PATH, null, 401, "UNAUTHENTICATED");
                var challenge = call("GET", "/api/auth/captcha", null, 200, null);
                call("POST", "/api/auth/login/password", Jdbc.json(Map.of("phone", "19900000001",
                        "password", password, "challengeId", challenge.get("challengeId").asText(),
                        "captcha", "T3ST")), 200, null);
                var noCsrf = HttpRequest.newBuilder(base.resolve(PATH))
                        .PUT(HttpRequest.BodyPublishers.ofString(UPDATE)).build();
                assertEquals(403, client.send(noCsrf, HttpResponse.BodyHandlers.discarding()).statusCode());
                call("GET", PATH + "?tenant=foreign", null, 400, "HOOK_CONFIG_INVALID");
                call("GET", PATH, "{}", 400, "HOOK_CONFIG_INVALID");
                for (String invalid : List.of("{}", UPDATE.replace("false", "0"), UPDATE.replace("0", "-1"),
                        UPDATE.replace("0", "1.5"), UPDATE.replace("0", "9007199254740992"),
                        UPDATE.replace("}", ",\"enabled\":true}"), UPDATE.replace("}", ",\"spaceId\":\"foreign\"}")))
                    call("PUT", PATH, invalid, 400, "HOOK_CONFIG_INVALID");
                assertTrue(requests.isEmpty());
                assertEquals(JSON.readTree(CURRENT), call("GET", PATH, null, 200, null));
                response = SAVED;
                assertEquals(JSON.readTree(SAVED), call("PUT", PATH, UPDATE, 200, null));
                assertEquals(List.of("GET:", "PUT:" + UPDATE), requests);
                checkFailures();
                try (var rows = sql.executeQuery("SELECT target_id FROM studio_iam_audit_view"
                        + " WHERE action='hook.context_compaction.disabled'")) {
                    assertTrue(rows.next());
                    assertEquals("1", rows.getString(1));
                    assertFalse(rows.next());
                }
                // The same workspace administrator loses platform rights without a new login.
                int before = requests.size();
                sql.executeUpdate("UPDATE studio_iam_user_view SET platform_admin=FALSE");
                call("GET", PATH, null, 403, "PLATFORM_ADMIN_REQUIRED");
                call("PUT", PATH, UPDATE, 403, "PLATFORM_ADMIN_REQUIRED");
                assertEquals(before, requests.size());
            }
            for (String mode : List.of("required", "off")) {
                var origins = new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", mode));
                var unavailable = new ExecutionLinks(ds, store, null,
                        new OfficialServiceClient(control, token, JSON.createArrayNode(), 4, origins));
                int before = requests.size();
                var error = assertThrows(Failure.class, () -> unavailable.contextCompaction(
                        new WorkspacePrincipal("tenant", "space", "user"), null));
                assertEquals("HOOK_RUNTIME_UNAVAILABLE", error.getMessage());
                assertEquals(before, requests.size());
            }
        } finally {
            gateway.stop(0);
        }
    }

    private void checkFailures() throws Exception {
        for (String invalid : List.of("{}", "invalid", CURRENT + CURRENT, SAVED.replace("08:01", "30:01"),
                SAVED.replace("succeeded", "running"), SAVED.replace("pi", "unknown"),
                SAVED.replace("\"runId\"", "\"summary\":\"private-text\",\"runId\""))) {
            response = invalid;
            call("GET", PATH, null, 503, "HOOK_RUNTIME_UNAVAILABLE");
        }
        response = CURRENT;
        call("PUT", PATH, UPDATE, 503, "HOOK_RUNTIME_UNAVAILABLE");
        status = 409;
        response = "{\"error\":\"HOOK_REVISION_CONFLICT\"}";
        call("PUT", PATH, UPDATE, 409, "HOOK_REVISION_CONFLICT");
        status = 503;
        response = "{\"error\":\"HOOK_STORAGE_UNAVAILABLE\"}";
        call("GET", PATH, null, 503, "HOOK_STORAGE_UNAVAILABLE");
        response = "{\"error\":\"private-text\"}";
        call("GET", PATH, null, 503, "HOOK_RUNTIME_UNAVAILABLE");
    }

    private JsonNode call(String method, String path, String body, int expected, String code) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path))
                .header("X-Studio-Owner", "foreign/foreign/foreign");
        if (body != null) request.header("Origin", ORIGIN).header("X-Studio-Request", "1")
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        var result = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, result.statusCode());
        var data = JSON.readTree(result.body());
        if (code != null) {
            assertEquals(code, data.get("error").textValue());
            assertFalse(result.body().contains("private-text"));
        }
        return data;
    }
}
