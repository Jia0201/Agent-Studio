package io.agentstudio.platform.identity;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.applications.AgentApiKeys;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.net.*;
import java.net.http.*;
import java.util.*;

public class AccountsApiTest {
    static final String PASSWORD = "Controlled-password-2026";
    Jdbc db;
    Accounts accounts;
    Resources resources;
    PlatformServer server;
    Map<String, String> admin;
    HttpClient client;
    CookieManager cookies;

    @BeforeEach
    void start() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds, PlatformSchema.CURRENT);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    return null;
                });
        accounts = new Accounts(db, true);
        resources = new Resources(db, new byte[32], Set.of("http://127.0.0.1:18107/v1"));
        admin = accounts.bootstrap("19900000001", PASSWORD, "测试管理员");
        var accountApi =
                new WorkbenchFixture(accounts, resources, Set.of("http://127.0.0.1:5180"), false);
        var blobs = new java.util.concurrent.ConcurrentHashMap<String, byte[]>();
        accountApi.assets =
                new AccountAssets(
                        accounts,
                        new AccountAssets.Blobs() {
                            public void put(String k, byte[] v) {
                                blobs.put(k, v);
                            }

                            public byte[] get(String k) {
                                return blobs.get(k);
                            }
                        });
        server =
                new PlatformServer(
                        0,
                        new ConfigurationStore(ds, db.schema),
                        Map.of(),
                        null,
                        accountApi.build());
        server.start();
        resetClient();
        login("19900000001", PASSWORD);
    }

    @AfterEach
    void stop() {
        if (server != null) server.close();
    }

    void resetClient() {
        cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        client = HttpClient.newBuilder().cookieHandler(cookies).build();
    }

    HttpResponse<String> call(String method, String path, Object body) throws Exception {
        return call(method, path, body, true, null);
    }

    HttpResponse<String> call(String method, String path, Object body, boolean csrf, String key)
            throws Exception {
        var b =
                HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/api" + path));
        if (csrf) b.header("Origin", "http://127.0.0.1:5180").header("X-Studio-Request", "1");
        if (key != null) b.header("Idempotency-Key", key);
        if (body != null) b.header("Content-Type", "application/json");
        b.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(Jdbc.json(body)));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    JsonNode json(HttpResponse<String> r) {
        try {
            return ConfigurationStore.JSON.readTree(r.body());
        } catch (Exception e) {
            throw new AssertionError(r.body());
        }
    }

    JsonNode ok(HttpResponse<String> r) {
        assertTrue(r.statusCode() >= 200 && r.statusCode() < 300, r.statusCode() + " " + r.body());
        return json(r);
    }

    void login(String phone, String password) throws Exception {
        var captcha = ok(call("GET", "/auth/captcha", null));
        ok(
                call(
                        "POST",
                        "/auth/login/password",
                        Map.of(
                                "phone",
                                phone,
                                "password",
                                password,
                                "challengeId",
                                captcha.path("challengeId").asText(),
                                "captcha",
                                "T3ST")));
    }

    String session() {
        return cookies.getCookieStore().getCookies().stream()
                .filter(c -> c.getName().equals("studio_session"))
                .findFirst()
                .orElseThrow()
                .getValue();
    }

    @Test
    void argon2MatchesActualLegacyNodeHashAndRejectsMalformedParameters() {
        assertTrue(
                Passwords.verify(
                        "$argon2id$v=19$m=19456,t=2,p=1$tVb4NDV+LEd8zWdVMX3tuA$KQatE/znFPepMfVZRQMO8wqXw/TUoZJKjw5CgKb1TzQ",
                        "Compatibility-测试-2026"));
        assertFalse(Passwords.verify("$argon2id$v=19$m=999999999,t=2,p=1$a$b", PASSWORD));
    }

    @Test
    void captchaIsBrowserBoundSingleUseAndCsrfRejectsMutation() throws Exception {
        assertEquals(
                403,
                call("PATCH", "/me/profile", Map.of("displayName", "evil"), false, null)
                        .statusCode());
        var challenge = ok(call("GET", "/auth/captcha", null));
        var payload =
                Map.of(
                        "phone",
                        "19900000001",
                        "password",
                        PASSWORD,
                        "challengeId",
                        challenge.path("challengeId").asText(),
                        "captcha",
                        "T3ST");
        resetClient();
        assertEquals(400, call("POST", "/auth/login/password", payload).statusCode());
        assertEquals(400, call("POST", "/auth/login/password", payload).statusCode());
        assertEquals(401, call("GET", "/auth/me", null).statusCode());
    }

    @Test
    void rejectedPasswordsPersistTheLockAndAuditWithoutIssuingAnotherSession() throws Exception {
        resetClient();
        for (int attempt = 0; attempt < 6; attempt++) {
            var captcha = ok(call("GET", "/auth/captcha", null));
            var reply =
                    call(
                            "POST",
                            "/auth/login/password",
                            Map.of(
                                    "phone",
                                    "19900000001",
                                    "password",
                                    attempt == 5 ? PASSWORD : "Incorrect-test-password",
                                    "challengeId",
                                    captcha.path("challengeId").asText(),
                                    "captcha",
                                    "T3ST"));
            assertEquals(401, reply.statusCode());
        }
        assertEquals(401, call("GET", "/auth/me", null).statusCode());
        db.read(
                c -> {
                    var state =
                            Jdbc.one(
                                    c,
                                    "SELECT failure_count,locked_until FROM studio_auth_lock WHERE"
                                        + " user_id=?",
                                    admin.get("userId"));
                    assertEquals(5, Jdbc.number(state, "failure_count"));
                    assertTrue(Jdbc.number(state, "locked_until") > System.currentTimeMillis());
                    var events =
                            Jdbc.rows(
                                    c,
                                    "SELECT result_code FROM studio_auth_login_log WHERE user_id=?"
                                        + " ORDER BY id",
                                    admin.get("userId"));
                    assertEquals(
                            List.of(
                                    "success",
                                    "login_failed",
                                    "login_failed",
                                    "login_failed",
                                    "login_failed",
                                    "lock_started",
                                    "locked"),
                            events.stream().map(row -> Jdbc.text(row, "result_code")).toList());
                    assertEquals(
                            1,
                            Jdbc.rows(
                                            c,
                                            "SELECT id FROM studio_auth_session WHERE user_id=?",
                                            admin.get("userId"))
                                    .size());
                    return null;
                });
    }

    @Test
    void spaceCreationIsIdempotentAndSwitchRotatesSession() throws Exception {
        String old = session(), path = "/tenants/" + admin.get("tenantId") + "/workspaces";
        var first = ok(call("POST", path, Map.of("name", "项目二"), true, "space-1"));
        assertEquals(first, ok(call("POST", path, Map.of("name", "项目二"), true, "space-1")));
        assertEquals(
                409, call("POST", path, Map.of("name", "other"), true, "space-1").statusCode());
        ok(call("POST", "/me/context", Map.of("workspaceId", first.path("id").asText())));
        assertNotEquals(old, session());
        assertNull(accounts.authenticate(old));
        db.read(
                c -> {
                    var prior =
                            Jdbc.one(
                                    c,
                                    "SELECT device_id,revoke_reason FROM studio_auth_session WHERE"
                                        + " token_hash=?",
                                    Passwords.digest(old));
                    var active =
                            Jdbc.one(
                                    c,
                                    "SELECT device_id,space_id FROM studio_auth_session WHERE"
                                        + " token_hash=?",
                                    Passwords.digest(session()));
                    assertEquals("switch_space", Jdbc.text(prior, "revoke_reason"));
                    assertFalse(Jdbc.text(prior, "device_id").isBlank());
                    assertEquals(Jdbc.text(prior, "device_id"), Jdbc.text(active, "device_id"));
                    assertEquals(first.path("id").asText(), Jdbc.text(active, "space_id"));
                    return null;
                });
        assertEquals(
                first.path("id").asText(),
                ok(call("GET", "/auth/me", null)).path("workspaceId").asText());
        assertEquals(
                403,
                call("POST", "/me/context", Map.of("workspaceId", UUID.randomUUID().toString()))
                        .statusCode());
    }

    @Test
    void tenantMemberCannotEscalateAndRevocationTakesEffectImmediately() throws Exception {
        String tenant = admin.get("tenantId"), space = admin.get("workspaceId");
        String member =
                ok(call(
                                "POST",
                                "/admin/members",
                                Map.of(
                                        "phone",
                                        "19900000002",
                                        "password",
                                        PASSWORD,
                                        "role",
                                        "member")))
                        .path("id")
                        .asText();
        var administrator = client;
        var adminCookies = cookies;
        resetClient();
        login("19900000002", PASSWORD);
        String memberToken = session();
        assertEquals(403, call("GET", "/tenants/" + tenant + "/members", null).statusCode());
        assertEquals(
                403,
                call(
                                "POST",
                                "/platform/tenants",
                                Map.of("name", "evil", "adminUserId", member),
                                true,
                                "t-1")
                        .statusCode());
        client = administrator;
        cookies = adminCookies;
        ok(
                call(
                        "PUT",
                        "/tenants/" + tenant + "/workspaces/" + space + "/members/" + member,
                        Map.of("role", "member", "enabled", false)));
        assertNull(accounts.authenticate(memberToken));
        assertEquals(
                409,
                call(
                                "PUT",
                                "/tenants/" + tenant + "/members/" + admin.get("userId"),
                                Map.of("role", "member", "enabled", false))
                        .statusCode());
    }

    @Test
    void passwordChangeRevokesOtherSessionsAndProfilePersists() throws Exception {
        String old = session();
        resetClient();
        login("19900000001", PASSWORD);
        String second = session();
        ok(call("PATCH", "/me/profile", Map.of("displayName", "新名称")));
        assertEquals("新名称", ok(call("GET", "/me", null)).path("displayName").asText());
        String next = "Replacement-password-2026";
        ok(
                call(
                        "POST",
                        "/me/password",
                        Map.of(
                                "currentPassword",
                                PASSWORD,
                                "newPassword",
                                next,
                                "confirmPassword",
                                next)));
        assertNull(accounts.authenticate(old));
        assertNull(accounts.authenticate(second));
        assertNotNull(accounts.authenticate(session()));
        resetClient();
        login("19900000001", next);
        assertEquals("新名称", ok(call("GET", "/me", null)).path("displayName").asText());
    }

    @Test
    void unifiedModelCrudEncryptsSecretsIsolatesOwnersAndRetiresOrphanedCredentials()
            throws Exception {
        // Removed standalone provider and credential management routes must not be reachable.
        assertEquals(501, call("GET", "/credentials", null).statusCode());
        assertEquals(501, call("GET", "/providers", null).statusCode());
        assertEquals(
                501,
                call(
                                "POST",
                                "/provider-connections/custom",
                                Map.of(
                                        "name",
                                        "Legacy",
                                        "protocol",
                                        "openai",
                                        "baseUrl",
                                        "http://127.0.0.1:18107/v1",
                                        "credentialAlias",
                                        "legacy",
                                        "apiKey",
                                        "controlled-secret-one"))
                        .statusCode());

        var created =
                ok(
                        call(
                                "POST",
                                "/deployments",
                                Map.of(
                                        "name",
                                        "Controlled",
                                        "model",
                                        "controlled-model",
                                        "protocol",
                                        "openai",
                                        "baseUrl",
                                        "http://127.0.0.1:18107/v1",
                                        "apiKey",
                                        "controlled-secret-one",
                                        "capabilities",
                                        Map.of(
                                                "operations",
                                                List.of("chat"),
                                                "parameters",
                                                List.of("temperature")),
                                        "parameters",
                                        Map.of("temperature", 0))));
        String model = created.path("id").asText();
        String credential = created.path("credentialId").asText();
        assertTrue(created.path("apiKeyConfigured").asBoolean());
        assertTrue(created.path("available").asBoolean());
        assertEquals("openai", created.path("protocol").asText());
        assertEquals("http://127.0.0.1:18107/v1", created.path("baseUrl").asText());

        String listBody = call("GET", "/deployments", null).body();
        assertFalse(listBody.contains("controlled-secret-one"));
        assertFalse(listBody.contains("ciphertext"));
        assertEquals(
                0,
                ok(call("GET", "/deployments", null))
                        .get(0)
                        .path("config")
                        .path("parameters")
                        .path("temperature")
                        .asInt(-1));

        // Edit without apiKey preserves encrypted credential; edit with apiKey rotates it.
        var renamed =
                ok(
                        call(
                                "PUT",
                                "/deployments/" + model,
                                Map.of(
                                        "name",
                                        "Controlled Updated",
                                        "model",
                                        "controlled-model-v2",
                                        "protocol",
                                        "openai",
                                        "baseUrl",
                                        "http://127.0.0.1:18107/v1",
                                        "apiKey",
                                        "controlled-secret-two",
                                        "capabilities",
                                        Map.of(
                                                "operations",
                                                List.of("chat"),
                                                "parameters",
                                                List.of("temperature")),
                                        "parameters",
                                        Map.of("temperature", 0))));
        assertEquals("Controlled Updated", renamed.path("name").asText());
        assertEquals("controlled-model-v2", renamed.at("/config/model").asText());
        var rows =
                db.read(
                        c ->
                                Jdbc.rows(
                                        c,
                                        "SELECT body_json FROM studio_res_version_view WHERE"
                                                + " resource_id=? ORDER BY revision",
                                        credential));
        assertEquals(2, rows.size());
        assertFalse(rows.toString().contains("controlled-secret-"));

        // Cross-user isolation on read, edit, and delete.
        ok(call("POST", "/admin/members", Map.of("phone", "19900000002", "password", PASSWORD)));
        resetClient();
        login("19900000002", PASSWORD);
        assertTrue(ok(call("GET", "/deployments", null)).isEmpty());
        assertEquals(
                404,
                call("GET", "/deployments/" + model + "/parameter-settings?operation=chat", null)
                        .statusCode());
        assertEquals(
                404,
                call("PUT", "/deployments/" + model, Map.of("name", "Hijack")).statusCode());
        assertEquals(404, call("DELETE", "/deployments/" + model, null).statusCode());

        // Owner deletes model: deployment vanishes and orphaned backing credential is retired.
        resetClient();
        login("19900000001", PASSWORD);
        assertTrue(ok(call("DELETE", "/deployments/" + model, null)).path("ok").asBoolean());
        assertTrue(ok(call("GET", "/deployments", null)).isEmpty());
        var credDeleted =
                db.read(
                        c ->
                                Jdbc.one(
                                        c,
                                        "SELECT deleted FROM studio_res_item_view WHERE id=?",
                                        credential));
        assertTrue(
                Boolean.TRUE.equals(credDeleted.get("deleted"))
                        || (credDeleted.get("deleted") instanceof Number n && n.intValue() == 1));
    }

    @Test
    void sharedPromptsEnforceWriterVersionAndSpaceBoundary() throws Exception {
        var input =
                Map.of(
                        "name",
                        "模板",
                        "content",
                        "你好 {{name}}",
                        "supportedOperations",
                        List.of("agent"));
        var prompt = ok(call("POST", "/prompt-templates", input));
        String id = prompt.path("id").asText();
        assertEquals("name", prompt.path("variables").get(0).path("name").asText());
        ok(
                call(
                        "PATCH",
                        "/prompt-templates/" + id,
                        Map.of("expectedVersion", 1, "content", "新内容")));
        assertEquals(
                409,
                call(
                                "PATCH",
                                "/prompt-templates/" + id,
                                Map.of("expectedVersion", 1, "content", "stale"))
                        .statusCode());
        assertEquals(
                2,
                ok(call("GET", "/prompt-templates/" + id + "/versions", null))
                        .path("items")
                        .size());
        ok(call("POST", "/admin/members", Map.of("phone", "19900000002", "password", PASSWORD)));
        resetClient();
        login("19900000002", PASSWORD);
        assertEquals(200, call("GET", "/prompt-templates/" + id, null).statusCode());
        assertEquals(403, call("DELETE", "/prompt-templates/" + id, null).statusCode());
        var space =
                ok(
                        call(
                                "POST",
                                "/tenants/" + admin.get("tenantId") + "/workspaces",
                                Map.of("name", "个人空间"),
                                true,
                                "private-space"));
        ok(call("POST", "/me/context", Map.of("workspaceId", space.path("id").asText())));
        assertEquals(404, call("GET", "/prompt-templates/" + id, null).statusCode());
    }

    @Test
    void providerCardsDoNotDistributeOldModelsAndOnlyAcceptScopedDiscovery() throws Exception {
        var catalog = ok(call("GET", "/provider-catalog", null));
        assertEquals(10, catalog.path("providers").size());
        for (var provider : catalog.path("providers")) {
            assertFalse(provider.path("routes").isEmpty());
            assertTrue(provider.path("models").isEmpty());
        }
        String path = "/provider-catalog/openai/models";
        var noKey = call("POST", path, Map.of());
        assertEquals(400, noKey.statusCode());
        assertEquals("no-store", noKey.headers().firstValue("Cache-Control").orElse(""));
        assertEquals(400, call("POST", path, Map.of("url", "https://example.org")).statusCode());
        assertEquals(403, call("POST", path, Map.of(), false, null).statusCode());
        assertEquals(404, call("POST", "/provider-catalog/unknown/models", Map.of()).statusCode());
    }

    @Test
    void catalogImportIsAtomicIdempotentAndParametersKeepZero() throws Exception {
        var body =
                Map.of(
                        "connectionName",
                        "公共模型测试",
                        "profileId",
                        "public-cn",
                        "apiKey",
                        "controlled-unused-catalog-key",
                        "idempotencyKey",
                        "catalog-test-001");
        var imported = ok(call("POST", "/provider-catalog/qwen/import", body));
        assertEquals(imported, ok(call("POST", "/provider-catalog/qwen/import", body)));
        assertTrue(imported.path("deploymentIds").size() > 0);
        assertEquals(0, imported.path("upstreamRequests").asInt(-1));
        String id = imported.path("deploymentIds").get(0).asText();
        var parameters =
                ok(call("GET", "/deployments/" + id + "/parameter-settings?operation=chat", null));
        long version = parameters.path("parameterDefinitionVersion").asLong();
        ok(
                call(
                        "PUT",
                        "/deployments/" + id + "/parameter-defaults",
                        Map.of(
                                "operation",
                                "chat",
                                "expectedDefinitionVersion",
                                version,
                                "settings",
                                Map.of("temperature", Map.of("mode", "custom", "value", 0)))));
        assertEquals(
                0,
                ok(call("GET", "/deployments/" + id + "/parameter-settings?operation=chat", null))
                        .path("resolvedParameters")
                        .path("temperature")
                        .asInt(-1));
        assertEquals(
                400,
                call(
                                "PUT",
                                "/deployments/" + id + "/parameter-defaults",
                                Map.of(
                                        "operation",
                                        "chat",
                                        "expectedDefinitionVersion",
                                        version,
                                        "settings",
                                        Map.of(
                                                "temperature",
                                                Map.of("mode", "custom", "value", 9))))
                        .statusCode());
        assertEquals(
                409,
                call(
                                "PUT",
                                "/deployments/" + id + "/parameter-defaults",
                                Map.of(
                                        "operation",
                                        "chat",
                                        "expectedDefinitionVersion",
                                        999,
                                        "settings",
                                        Map.of()))
                        .statusCode());

        // Selective catalog import without connectionName/profileId, plus isolated edit & delete.
        var selective =
                ok(
                        call(
                                "POST",
                                "/provider-catalog/deepseek/import",
                                Map.of(
                                        "apiKey",
                                        "controlled-deepseek-key-1",
                                        "modelIds",
                                        List.of("deepseek-v4-pro", "deepseek-v4-flash"),
                                        "idempotencyKey",
                                        "catalog-selective-001")));
        assertEquals(2, selective.path("deploymentIds").size());
        String firstId = selective.path("deploymentIds").get(0).asText();
        String secondId = selective.path("deploymentIds").get(1).asText();
        // Setting personal default moves that model to the first element in GET /deployments.
        var principal =
                new io.agentstudio.platform.context.WorkspacePrincipal(
                        admin.get("tenantId"), admin.get("workspaceId"), admin.get("userId"));
        var userDefaults = new io.agentstudio.platform.persistence.UserModelDefaults(db);
        userDefaults.set(principal, secondId);
        var ordered = ok(call("GET", "/deployments", null));
        assertEquals(secondId, ordered.get(0).path("id").asText());
        userDefaults.set(principal, null);
        var editedCatalog =
                ok(
                        call(
                                "PUT",
                                "/deployments/" + firstId,
                                Map.of(
                                        "name",
                                        "DeepSeek 主力",
                                        "model",
                                        "deepseek-custom",
                                        "baseUrl",
                                        "https://other.example.com/v1",
                                        "apiKey",
                                        "controlled-deepseek-key-2")));
        assertEquals("DeepSeek 主力", editedCatalog.path("name").asText());
        assertEquals("deepseek-custom", editedCatalog.at("/config/model").asText());
        assertEquals("https://other.example.com/v1", editedCatalog.path("baseUrl").asText());
        ok(call("DELETE", "/deployments/" + firstId, null));
        var remaining = ok(call("GET", "/deployments", null));
        boolean secondStillAvailable = false;
        for (var item : remaining) {
            if (secondId.equals(item.path("id").asText())) {
                secondStillAvailable = item.path("available").asBoolean();
            }
        }
        assertTrue(secondStillAvailable);
    }

    // H2 lacks MySQL JSON_UNQUOTE, which unwraps the scalar prompt filter argument.
    public static String unquote(String encoded) throws Exception {
        return ConfigurationStore.JSON.readTree(encoded).asText();
    }

    @Test
    void promptPagesAreBoundedFilteredAndCursorTiedToSpace() throws Exception {
        db.read(
                c -> {
                    try (var st = c.createStatement()) {
                        st.execute(
                                "CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR"
                                    + " 'io.agentstudio.platform.identity.AccountsApiTest.unquote'");
                    }
                    return null;
                });
        for (String name : List.of("page-Alpha", "page-Bravo", "page-Charlie"))
            ok(
                    call(
                            "POST",
                            "/prompt-templates",
                            Map.of(
                                    "name",
                                    name,
                                    "content",
                                    "内容",
                                    "category",
                                    "测试",
                                    "supportedOperations",
                                    List.of("agent"))));
        var first =
                ok(
                        call(
                                "GET",
                                "/prompt-templates?search=page-&operation=agent&sort=name&limit=2",
                                null));
        assertEquals(2, first.path("items").size());
        assertEquals("page-Alpha", first.path("items").get(0).path("name").asText());
        assertFalse(first.path("items").get(0).has("usageCount"));
        String cursor = first.path("nextCursor").asText();
        var next =
                ok(
                        call(
                                "GET",
                                "/prompt-templates?search=page-&operation=agent&sort=name&limit=2&cursor="
                                        + cursor,
                                null));
        assertEquals(1, next.path("items").size());
        assertEquals("page-Charlie", next.path("items").get(0).path("name").asText());
        assertTrue(next.path("nextCursor").isNull());
        assertEquals(
                400,
                call("GET", "/prompt-templates?sort=name&cursor=" + cursor, null).statusCode());
        var owner = accounts.authenticate(session());
        for (int i = 0; i < 98; i++) {
            resources.prompt(owner, null, Jdbc.node(Map.of(
                    "name", "page-extra-" + i, "content", "示例", "supportedOperations", List.of("agent"))));
        }
        String templates = "/prompt-templates?search=page-&sort=name";
        assertEquals(12, ok(call("GET", templates, null)).path("items").size());
        var full = ok(call("GET", templates + "&limit=100", null));
        assertEquals(100, full.path("items").size());
        var last = ok(call("GET", templates + "&limit=100&cursor=" + full.get("nextCursor").asText(), null));
        assertEquals(1, last.path("items").size());
        assertTrue(last.path("nextCursor").isNull());
        assertEquals(400, call("GET", "/prompt-templates?limit=101", null).statusCode());
        assertTrue(ok(call("GET", "/prompt-templates?search=%25", null)).path("items").isEmpty());
    }

    @Test
    void apiKeysAreHashedScopedRevocableAndDoNotGrantAdministration() throws Exception {
        var actor = accounts.authenticate(session());
        var application =
                new ConfigurationStore(db.source, db.schema)
                        .save(
                                new WorkspacePrincipal(
                                        actor.tenantId(), actor.spaceId(), actor.userId()),
                                null,
                                null,
                                "key-application",
                                ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION));
        String app = application.path("id").asText();
        assertEquals(
                app,
                ok(call("GET", "/agent-api-keys/options", null))
                        .path("items")
                        .get(0)
                        .path("id")
                        .asText());
        var created =
                ok(
                        call(
                                "POST",
                                "/agent-api-keys",
                                Map.of(
                                        "name",
                                        "网页调用",
                                        "applicationIds",
                                        List.of(app),
                                        "expiresInDays",
                                        30)));
        String secret = created.path("secret").asText(), id = created.path("id").asText();
        assertFalse(created.has("secretHash"));
        assertEquals("••••", created.path("mask").asText());
        var keys = new AgentApiKeys(resources);
        assertEquals(actor.userId(), keys.authorize(secret, actor.spaceId(), app).userId());
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> keys.authorize(secret, actor.spaceId(), "foreign-agent"));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> keys.authorize(secret, "foreign-space", app));
        var listed = call("GET", "/agent-api-keys", null);
        assertFalse(listed.body().contains(secret));
        assertFalse(listed.body().contains("secretHash"));
        assertFalse(
                db.read(
                                c ->
                                        Jdbc.rows(
                                                c,
                                                "SELECT body_json FROM studio_res_version_view"
                                                        + " WHERE resource_id=?",
                                                id))
                        .toString()
                        .contains(secret.substring(42)));
        ok(call("POST", "/admin/members", Map.of("phone", "19900000002", "password", PASSWORD)));
        var ownerClient = client;
        var ownerCookies = cookies;
        resetClient();
        login("19900000002", PASSWORD);
        assertTrue(ok(call("GET", "/agent-api-keys", null)).path("items").isEmpty());
        assertEquals(404, call("DELETE", "/agent-api-keys/" + id, null).statusCode());
        assertEquals(
                404,
                call(
                                "POST",
                                "/agent-api-keys",
                                Map.of(
                                        "name",
                                        "越权",
                                        "applicationIds",
                                        List.of(app),
                                        "expiresInDays",
                                        30))
                        .statusCode());
        client = ownerClient;
        cookies = ownerCookies;
        ok(call("DELETE", "/agent-api-keys/" + id, null));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> keys.authorize(secret, actor.spaceId(), app));
    }

    @Test
    void expiredSessionsAndRemovedRolesCannotWriteWithStaleActor() throws Exception {
        String token = session();
        var stale = accounts.authenticate(token);
        var member =
                ok(call(
                                "POST",
                                "/admin/members",
                                Map.of("phone", "19900000002", "password", PASSWORD)))
                        .path("id")
                        .asText();
        var adminClient = client;
        var adminCookies = cookies;
        resetClient();
        login("19900000002", PASSWORD);
        String prompt =
                ok(call(
                                "POST",
                                "/prompt-templates",
                                Map.of(
                                        "name",
                                        "成员模板",
                                        "content",
                                        "original",
                                        "supportedOperations",
                                        List.of("agent"))))
                        .path("id")
                        .asText();
        client = adminClient;
        cookies = adminCookies;
        db.tx(
                c -> {
                    Jdbc.update(
                            c,
                            "UPDATE studio_org_space_member_view SET role='member' WHERE user_id=?"
                                + " AND space_id=?",
                            stale.userId(),
                            stale.spaceId());
                    return null;
                });
        var denied =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () ->
                                resources.prompt(
                                        stale,
                                        prompt,
                                        ConfigurationStore.JSON.readTree(
                                                "{\"expectedVersion\":1,\"content\":\"unauthorized\"}")));
        assertEquals(403, denied.status);
        assertEquals("original", resources.get(stale, "prompt", prompt).path("content").asText());
        db.tx(
                c -> {
                    Jdbc.update(
                            c,
                            "UPDATE studio_auth_session_view SET expires_at=? WHERE token_hash=?",
                            System.currentTimeMillis() - 1,
                            Passwords.digest(token));
                    return null;
                });
        assertNull(accounts.authenticate(token));
        assertEquals(401, call("GET", "/auth/me", null).statusCode());
    }

    @Test
    void avatarIsDecodedBoundToAccountAndDeletedWithoutDeletingOtherObjects() throws Exception {
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(
                new java.awt.image.BufferedImage(32, 16, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "png",
                png);
        var payload = new java.io.ByteArrayOutputStream();
        payload.write(
                "--TESTBOUNDARY\r\nContent-Disposition: form-data; name=\"file\"; filename=\"avatar.png\"\r\nContent-Type: image/png\r\n\r\n"
                        .getBytes());
        payload.write(png.toByteArray());
        payload.write("\r\n--TESTBOUNDARY--\r\n".getBytes());
        var req =
                HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + server.port() + "/api/me/avatar"))
                        .header("Origin", "http://127.0.0.1:5180")
                        .header("X-Studio-Request", "1")
                        .header("Content-Type", "multipart/form-data; boundary=TESTBOUNDARY")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(payload.toByteArray()))
                        .build();
        var response = ok(client.send(req, HttpResponse.BodyHandlers.ofString()));
        assertTrue(response.path("avatar").path("url").asText().startsWith("/api/me/avatar?v="));
        var first = call("GET", "/me/avatar", null);
        assertEquals(200, first.statusCode());
        var conditional =
                HttpRequest.newBuilder(req.uri())
                        .header("If-None-Match", first.headers().firstValue("ETag").orElseThrow())
                        .GET()
                        .build();
        assertEquals(
                "private, no-cache", first.headers().firstValue("Cache-Control").orElseThrow());
        var unchanged = client.send(conditional, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(304, unchanged.statusCode());
        assertEquals(0, unchanged.body().length);
        ok(client.send(req, HttpResponse.BodyHandlers.ofString()));
        assertEquals(
                200, client.send(conditional, HttpResponse.BodyHandlers.discarding()).statusCode());
        ok(call("DELETE", "/me/avatar", null));
        assertEquals(
                404, client.send(conditional, HttpResponse.BodyHandlers.discarding()).statusCode());
        ok(call("POST", "/auth/logout", Map.of()));
        assertEquals(
                401, client.send(conditional, HttpResponse.BodyHandlers.discarding()).statusCode());
        assertThrows(
                ConfigurationStore.Failure.class, () -> AccountAssets.image("<svg/>".getBytes()));
    }
}
