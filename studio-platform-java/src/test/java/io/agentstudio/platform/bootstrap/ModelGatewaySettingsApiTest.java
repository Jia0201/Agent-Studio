package io.agentstudio.platform.bootstrap;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class ModelGatewaySettingsApiTest {
    private static final String PATH = "/api/settings/model-gateway";
    private static final String ORIGIN = "http://127.0.0.1:5180";
    private final String token = UUID.randomUUID().toString();
    private final HttpClient browser = HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    private URI base;
    private String requestKey = UUID.randomUUID().toString();

    @Test
    void existingLimitsMigrateWithoutOverwritingDeliberateLowerValuesOrMetrics() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        var store = new io.agentstudio.platform.persistence.ModelGatewayStore(new Jdbc(ds));
        var script = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/resources/db/platform/upgrade-model-gateway-limits.sql"));
        String migrate = script.substring(script.indexOf("UPDATE studio_model_gateway"));
        try (var connection = ds.getConnection(); var sql = connection.createStatement()) {
            ProjectionFixture.install(connection);
            var defaults = store.load();
            assertEquals(100, defaults.rps());
            assertEquals(1000, defaults.rpm());
            assertEquals(50, defaults.concurrency());
            sql.executeUpdate("UPDATE studio_model_gateway SET rps=0,rpm=0,max_concurrency=64,call_count=42");
            assertEquals(defaults, store.load());
            assertEquals(1, sql.executeUpdate(migrate));
            assertEquals(defaults, store.load());
            assertEquals(0, sql.executeUpdate(migrate));
            sql.executeUpdate("UPDATE studio_model_gateway SET revision=5,rps=127,rpm=2500,max_concurrency=128");
            var clamped = store.load();
            assertEquals(100, clamped.rps());
            assertEquals(1000, clamped.rpm());
            assertEquals(100, clamped.concurrency());
            assertEquals(1, sql.executeUpdate(migrate));
            assertEquals(clamped, store.load());
            sql.executeUpdate("UPDATE studio_model_gateway SET rps=13,rpm=123,max_concurrency=64");
            assertEquals(0, sql.executeUpdate(migrate));
            assertEquals(13, store.load().rps());
            assertEquals(123, store.load().rpm());
            assertEquals(64, store.load().concurrency());
            assertEquals(5, store.load().revision());
            assertEquals(42, store.totals().calls());
        }
    }

    @Test
    void platformAdminPolicyIsAtomicIdempotentAndDurable() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        var config = new PlatformConfiguration(Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution"));
        try (var connection = ds.getConnection(); var sql = connection.createStatement()) {
            ProjectionFixture.install(connection);
            sql.execute(io.agentstudio.platform.persistence.H2Json.INSTALL);
            var db = new Jdbc(ds);
            var store = new ConfigurationStore(ds);
            var accounts = new Accounts(db, true);
            String password = UUID.randomUUID() + "-Aa1";
            var admin = accounts.bootstrap("19900000001", password, "测试管理员");
            var resources = new Resources(db, new byte[32], Set.of());
            var endpoint = URI.create("http://127.0.0.1:18000");
            var official = new OfficialServiceClient(endpoint, token, JSON.createArrayNode(), 4, config.origins());
            var links = new ExecutionLinks(ds, store, null, official);
            try (var modules = WorkbenchModules.create(accounts, resources,
                    Set.of(ORIGIN), false, store, links, null, null, null, config);
                 var server = new PlatformServer(0, store, Map.of(), links, modules.api())) {
                server.start();
                base = URI.create("http://127.0.0.1:" + server.port());
                call("GET", PATH, null, 401, "UNAUTHENTICATED");
                var challenge = call("GET", "/api/auth/captcha", null, 200, null);
                call("POST", "/api/auth/login/password", Jdbc.json(Map.of("phone", "19900000001",
                        "password", password, "challengeId", challenge.get("challengeId").asText(),
                        "captcha", "T3ST")), 200, null);
                sql.execute("ALTER TABLE studio_model_gateway DROP COLUMN rps");
                sql.executeUpdate("UPDATE studio_model_gateway SET rpm=0,max_concurrency=64");
                var defaults = call("GET", PATH, null, 200, null);
                var withRate = (com.fasterxml.jackson.databind.node.ObjectNode) defaults.get("policy").deepCopy();
                call("PUT", PATH, withRate.put("rps", 50).toString(), 503, "MODEL_GATEWAY_UNAVAILABLE");
                assertEquals(0, resources.gatewayStore.load().revision());
                sql.execute("ALTER TABLE studio_model_gateway ADD COLUMN rps INT UNSIGNED NOT NULL DEFAULT 100");
                var examples = JSON.readTree(java.nio.file.Files.readString(
                        java.nio.file.Path.of("../studio-contracts/fixtures/model-gateway.json")));
                assertEquals(examples.at("/valid/policy"), defaults.get("policy"));
                for (var invalid : examples.get("invalid")) {
                    var input = (com.fasterxml.jackson.databind.node.ObjectNode) defaults.get("policy").deepCopy();
                    input.set(invalid.get(0).asText(), invalid.get(1));
                    call("PUT", PATH, input.toString(), 400, "MODEL_GATEWAY_INVALID");
                }
                assertEquals(0, defaults.at("/policy/revision").asInt(-1));
                assertEquals(50, defaults.at("/policy/concurrency").asInt());
                assertEquals(100, defaults.at("/policy/rps").asInt());
                assertEquals(1000, defaults.at("/policy/rpm").asInt());
                var request = defaults.get("policy").deepCopy();
                var body = (com.fasterxml.jackson.databind.node.ObjectNode) request;
                body.put("rpm", 1).put("concurrency", 2).put("timeoutSeconds", 3).put("rps", 50);
                call("PUT", PATH, body.deepCopy().put("rps", 2.0).toString(), 400, "MODEL_GATEWAY_INVALID");
                call("PUT", PATH, body.deepCopy().put("rpm", -1).toString(), 400, "MODEL_GATEWAY_INVALID");
                call("PUT", PATH, body.deepCopy().put("secret", "x").toString(), 400, "MODEL_GATEWAY_INVALID");
                var saved = call("PUT", PATH, body.toString(), 200, null);
                String firstKey = requestKey;
                assertEquals(1, saved.at("/policy/revision").asLong());
                assertEquals(50, saved.at("/policy/rps").asInt());
                call("PUT", PATH, body.deepCopy().put("rps", 1).toString(), 409, "MODEL_GATEWAY_CONFLICT");
                assertEquals(saved, call("PUT", PATH, body.toString(), 200, null));
                requestKey = UUID.randomUUID().toString();
                call("PUT", PATH, body.toString(), 409, "MODEL_GATEWAY_CONFLICT");
                var traffic = resources.gatewayTraffic;
                assertEquals(3, traffic.admit().timeoutSeconds());
                assertNull(traffic.admit());
                traffic.finish(true, 17);
                var metrics = call("GET", PATH, null, 200, null).get("metrics");
                assertEquals(1, metrics.get("calls").asLong());
                assertEquals(1, metrics.get("failures").asLong());
                assertEquals(1, metrics.get("limited").asLong());
                assertEquals(17, metrics.get("tokens").asLong());
                var recovered = new Resources(db, new byte[32], Set.of()).gatewayTraffic.settings(null);
                assertEquals(1, recovered.policy().rpm());
                assertEquals(50, recovered.policy().rps());
                assertEquals(17, recovered.metrics().tokens());
                assertEquals(1, Jdbc.rows(connection,
                        "SELECT id FROM studio_iam_audit_view WHERE action='model.gateway.update'").size());
                var next = body.deepCopy().put("revision", 1).put("rpm", 5);
                next.remove("rps");
                sql.execute("ALTER TABLE studio_iam_audit ADD CONSTRAINT reject_update "
                        + "CHECK (action_code <> 'model.gateway.update' OR target_id <> '2')");
                call("PUT", PATH, next.toString(), 503, "MODEL_GATEWAY_UNAVAILABLE");
                assertEquals(1, call("GET", PATH, null, 200, null).at("/policy/revision").asInt());
                assertEquals(1, resources.gatewayStore.load().revision());
                sql.execute("ALTER TABLE studio_iam_audit DROP CONSTRAINT reject_update");
                var second = call("PUT", PATH, next.toString(), 200, null);
                assertEquals(2, second.at("/policy/revision").asInt());
                assertEquals(50, second.at("/policy/rps").asInt());
                assertEquals(second, call("PUT", PATH, next.toString(), 200, null));
                requestKey = firstKey;
                assertEquals(saved, call("PUT", PATH, body.toString(), 200, null));
                call("PUT", PATH, next.deepCopy().put("revision", 2).toString(), 409, "MODEL_GATEWAY_CONFLICT");
                assertEquals(second, call("GET", PATH, null, 200, null));
                assertEquals(5, traffic.admit().rpm());
                traffic.finish(false, 0);
                assertEquals(2, Jdbc.rows(connection,
                        "SELECT id FROM studio_iam_audit_view WHERE action='model.gateway.update'").size());
                sql.executeUpdate("UPDATE studio_iam_user_view SET platform_admin=FALSE");
                call("GET", PATH, null, 403, "PLATFORM_ADMIN_REQUIRED");
                call("PUT", PATH, body.toString(), 403, "PLATFORM_ADMIN_REQUIRED");
            }
        }
    }

    private JsonNode call(String method, String path, String body, int status, String error) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).header("X-Studio-Owner", "other/other/other")
                .header("Authorization", "Bearer " + UUID.randomUUID())
                .header("Origin", ORIGIN).header("X-Studio-Request", "1");
        if (method.equals("PUT")) request.header("Idempotency-Key", requestKey);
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
