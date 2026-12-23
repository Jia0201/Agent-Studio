package io.agentstudio.platform.bootstrap;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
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
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

class AgentGatewaySettingsApiTest {
    private static final String PATH = "/api/settings/agent-gateway";
    private static final String CONTROL = "/internal/isolated/api/v1/gateway-policy";
    private static final String ORIGIN = "http://127.0.0.1:5180";
    private final String token = UUID.randomUUID().toString();
    private final HttpClient browser = HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    private final List<Boolean> calls = new CopyOnWriteArrayList<>();
    private URI base;
    private volatile String policy;
    private volatile int status = 200;

    @Test
    void onlyCurrentPlatformAdminsCanReadThePrimaryGatewayPolicy() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        var gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var config = new PlatformConfiguration(Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution"));
        try (var connection = ds.getConnection(); var sql = connection.createStatement()) {
            ProjectionFixture.install(connection);
            sql.execute(io.agentstudio.platform.persistence.H2Json.INSTALL);
            var db = new Jdbc(ds);
            var store = new ConfigurationStore(ds);
            var accounts = new Accounts(db, true);
            String password = UUID.randomUUID() + "-Aa1";
            var admin = accounts.bootstrap("19900000001", password, "测试管理员");
            String owner = String.join("/", admin.get("tenantId"), admin.get("workspaceId"), admin.get("userId"));
            var fixtures = JSON.readTree(Path.of("../studio-contracts/fixtures/agent-gateway-policy.json").toFile());
            var current = ((ObjectNode) fixtures.at("/valid/0")).deepCopy();
            current.put("port", gateway.getAddress().getPort());
            policy = current.toString();
            gateway.createContext("/", x -> {
                try (x) {
                    var headers = x.getRequestHeaders();
                    calls.add(CONTROL.equals(x.getRequestURI().toString()) && "GET".equals(x.getRequestMethod())
                            && List.of(owner).equals(headers.get("X-Studio-Owner"))
                            && List.of("Bearer " + token).equals(headers.get("Authorization"))
                            && !headers.containsKey("Cookie") && !headers.containsKey("Origin")
                            && !headers.containsKey("X-Builder-Internal-Token") && x.getRequestBody().read() == -1);
                    byte[] payload = policy.getBytes(UTF_8);
                    x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                    if (status == 307) x.getResponseHeaders().set("Location", "/redirect");
                    x.sendResponseHeaders(status, payload.length);
                    x.getResponseBody().write(payload);
                }
            });
            gateway.start();
            var endpoint = URI.create("http://127.0.0.1:" + gateway.getAddress().getPort());
            var official = new OfficialServiceClient(endpoint, token, JSON.createArrayNode(), 4, config.origins());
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
                call("PUT", PATH, "{}", 405, "METHOD_NOT_ALLOWED");
                call("GET", PATH + "?workspaceId=other", null, 400, "INVALID_REQUEST");
                call("GET", PATH, "{}", 400, "INVALID_REQUEST");
                assertTrue(calls.isEmpty());
                assertEquals(current, call("GET", PATH, null, 200, null));
                assertEquals(List.of(true), calls);
                checkInvalidResponses(current);
                status = 200;
                for (var example : fixtures.get("valid")) {
                    policy = example.toString();
                    assertEquals(example, call("GET", PATH, null, 200, null));
                }
                for (var invalid : fixtures.get("invalid")) {
                    policy = invalid.toString();
                    call("GET", PATH, null, 503, "AGENT_GATEWAY_UNAVAILABLE");
                }
                int before = calls.size();
                sql.executeUpdate("UPDATE studio_iam_user_view SET platform_admin=FALSE");
                call("GET", PATH, null, 403, "PLATFORM_ADMIN_REQUIRED");
                assertEquals(before, calls.size());
                assertFalse(calls.contains(false));
            }
        } finally {
            gateway.stop(0);
        }
    }

    private void checkInvalidResponses(ObjectNode current) throws Exception {
        var withOrigin = current.deepCopy().put("modelEndpointAllowlistCount", 1);
        for (String origin : List.of("https://" + token + ".example.org", "https://example.org:65536",
                "https://example.org/private", "https://user@example.org", "https://example.org?key=value")) {
            withOrigin.putArray("modelEndpointOrigins").add(origin);
            policy = withOrigin.toString();
            call("GET", PATH, null, 503, "AGENT_GATEWAY_UNAVAILABLE");
        }
        withOrigin.putArray("modelEndpointOrigins").add("https://a.example.org").add("https://b.example.org");
        for (var invalid : List.of("{}", withOrigin.toString(), current + "{}", current + " ".repeat(65536),
                "{\"port\":1," + current.toString().substring(1),
                current.deepCopy().put("port", 1.0).toString(),
                current.deepCopy().put("port", 65536).toString(),
                withOrigin.deepCopy().put("modelEndpointOrigins", "https://example.org").toString(),
                current.deepCopy().put("secret", token).toString(),
                current.deepCopy().put("bindScope", token).toString(),
                current.deepCopy().put("requestRateLimit", "false").toString())) {
            policy = invalid;
            call("GET", PATH, null, 503, "AGENT_GATEWAY_UNAVAILABLE");
        }
        status = 307;
        int before = calls.size();
        call("GET", PATH, null, 503, "AGENT_GATEWAY_UNAVAILABLE");
        assertEquals(before + 1, calls.size());
        status = 401;
        policy = JSON.createObjectNode().put("error", token).toString();
        call("GET", PATH, null, 503, "AGENT_GATEWAY_UNAVAILABLE");
    }

    private JsonNode call(String method, String path, String body, int status, String error) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).header("X-Studio-Owner", "other/other/other")
                .header("Authorization", "Bearer " + UUID.randomUUID())
                .header("Origin", ORIGIN).header("X-Studio-Request", "1");
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        var response = browser.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertFalse(response.body().contains(token));
        var data = JSON.readTree(response.body());
        if (error != null) assertEquals(error, data.path("code").textValue());
        return data;
    }
}
