package io.agentstudio.platform.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentstudio.platform.config.PlatformConfiguration;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class WorkbenchModulesTest {
    private static final String ORIGIN = "http://127.0.0.1:5180";

    @Test
    void productionAssemblyEnforcesSessionAndRoutesAcrossDomains() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (var connection = ds.getConnection();
                var statement = connection.createStatement()) {
            ProjectionFixture.install(connection);
            statement.execute(io.agentstudio.platform.persistence.H2Json.INSTALL);
            var db = new Jdbc(ds);
            var accounts = new Accounts(db, true);
            String password = "Controlled-password-2026";
            accounts.bootstrap("19900000001", password, "测试管理员");
            var store = new ConfigurationStore(ds);
            try (var modules =
                            WorkbenchModules.create(
                                    accounts,
                                    new Resources(db, new byte[32], Set.of()),
                                    Set.of(ORIGIN),
                                    false,
                                    store,
                                    null,
                                    null,
                                    null,
                                    null,
                                    new PlatformConfiguration(Map.of()));
                    var server = new PlatformServer(0, store, Map.of(), null, modules.api())) {
                server.start();
                URI api = URI.create("http://127.0.0.1:" + server.port() + "/api/");
                var client =
                        HttpClient.newBuilder()
                                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                                .build();
                var paths =
                        List.of(
                                "deployments",
                                "auth/me",
                                "conversations",
                                "agent-applications",
                                "prompt-templates",
                                "skill-workspaces",
                                "knowledge-bases",
                                "studio/mcp-workspaces",
                                "studio/external-agent-connections",
                                "studio/resource-entry");
                for (String path : paths)
                    assertEquals(401, get(client, api.resolve(path)).statusCode(), path);
                var observations = api.resolve("observability/v1/traces");
                assertEquals(401, get(client, observations).statusCode());
                var evaluation = api.resolve("eval/v1/suites");
                assertEquals(401, get(client, evaluation).statusCode());
                var policy = api.resolve("studio/mcp-gateway/policy");
                assertEquals(401, get(client, policy).statusCode());
                var captcha =
                        ConfigurationStore.JSON.readTree(
                                get(client, api.resolve("auth/captcha")).body());
                var login =
                        HttpRequest.newBuilder(api.resolve("auth/login/password"))
                                .header("Origin", ORIGIN)
                                .header("X-Studio-Request", "1")
                                .header("Content-Type", "application/json")
                                .POST(
                                        HttpRequest.BodyPublishers.ofString(
                                                Jdbc.json(
                                                        Map.of(
                                                                "phone",
                                                                "19900000001",
                                                                "password",
                                                                password,
                                                                "challengeId",
                                                                captcha.path("challengeId")
                                                                        .asText(),
                                                                "captcha",
                                                                "T3ST"))))
                                .build();
                assertEquals(
                        200,
                        client.send(login, HttpResponse.BodyHandlers.discarding()).statusCode());
                for (String path : paths)
                    assertEquals(200, get(client, api.resolve(path)).statusCode(), path);
                verifyConnectionDraft(client, api.resolve("studio/external-agent-connections"));
                var unavailable = get(client, policy);
                assertEquals(503, unavailable.statusCode());
                assertEquals("MCP_GATEWAY_UNAVAILABLE",
                        ConfigurationStore.JSON.readTree(unavailable.body()).path("code").asText());
                assertEquals(400, get(client, URI.create(policy + "?url=other")).statusCode());
                assertEquals(405, client.send(write(policy).POST(HttpRequest.BodyPublishers.noBody())
                        .build(), HttpResponse.BodyHandlers.discarding()).statusCode());
                assertEquals(400, client.send(write(policy).method("GET", HttpRequest.BodyPublishers.ofString("{}"))
                        .build(), HttpResponse.BodyHandlers.discarding()).statusCode());
                assertEquals(503, get(client, observations).statusCode());
                assertEquals(503, get(client, evaluation).statusCode());
                assertEquals(403, client.send(HttpRequest.newBuilder(evaluation)
                        .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());
                var noCsrf =
                        HttpRequest.newBuilder(api.resolve("deployments"))
                                .POST(HttpRequest.BodyPublishers.noBody())
                                .build();
                assertEquals(
                        403,
                        client.send(noCsrf, HttpResponse.BodyHandlers.discarding()).statusCode());

                // The same session must reach both proxies after losing admin rights.
                // The test has no configured upstream, so 503 means the membership check passed.
                statement.executeUpdate("UPDATE studio_iam_user_view SET platform_admin=FALSE");
                assertEquals(403, get(client, policy).statusCode());
                statement.executeUpdate("UPDATE studio_org_tenant_member_view SET role='member'");
                statement.executeUpdate("UPDATE studio_org_space_member_view SET role='member'");
                assertEquals("member", ConfigurationStore.JSON.readTree(
                        get(client, api.resolve("auth/me")).body()).path("role").asText());
                var endpoints = List.of(observations, api.resolve("observability/v1/metrics/overview"), evaluation);
                for (URI endpoint : endpoints) assertEquals(503, get(client, endpoint).statusCode());
                for (String membership : List.of("space", "tenant")) {
                    var sql = "UPDATE studio_org_" + membership + "_member_view SET enabled=";
                    statement.executeUpdate(sql + "FALSE");
                    for (URI endpoint : endpoints) assertEquals(401, get(client, endpoint).statusCode());
                    statement.executeUpdate(sql + "TRUE");
                }
            }
        }
    }

    private void verifyConnectionDraft(HttpClient client, URI url) throws Exception {
        var config = Jdbc.node(Map.of(
                "name", "Orders", "url", "https://orders.example.invalid/agent",
                "goal", "Read orders", "observationMode", "basic",
                "credentialAlias", "", "timeoutSeconds", 30));
        var data = HttpRequest.BodyPublishers.ofString(Jdbc.json(config));
        var blocked = HttpRequest.newBuilder(url).POST(data).build();
        assertEquals(403, client.send(blocked, HttpResponse.BodyHandlers.discarding()).statusCode());
        var check = write(URI.create(url + "/validate")).POST(data).build();
        var result = client.send(check, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, result.statusCode());
        assertEquals(false, ConfigurationStore.JSON.readTree(result.body()).get("networkTested").asBoolean());
        var duplicate = write(url).header("Idempotency-Key", "first")
                .header("Idempotency-Key", "second").POST(data).build();
        assertEquals(400, client.send(duplicate, HttpResponse.BodyHandlers.discarding()).statusCode());
        var create = write(url).header("Idempotency-Key", "draft-key").POST(data).build();
        var first = client.send(create, HttpResponse.BodyHandlers.ofString());
        assertEquals(201, first.statusCode());
        var saved = ConfigurationStore.JSON.readTree(first.body());
        assertEquals(config, saved.get("configuration"));
        assertEquals(saved, ConfigurationStore.JSON.readTree(
                client.send(create, HttpResponse.BodyHandlers.ofString()).body()));
        var legacy = ConfigurationStore.JSON.readTree(get(client, url).body());
        assertEquals(1, legacy.size());
        assertEquals(saved, legacy.at("/items/0"));
        var paged = get(client, URI.create(url + "?page=1&pageSize=12&search=read+orders&sort=updated"));
        assertEquals(200, paged.statusCode());
        assertEquals(Jdbc.node(Map.of("items", List.of(saved), "total", 1, "page", 1, "pageSize", 12)),
                ConfigurationStore.JSON.readTree(paged.body()));
        assertEquals(400, get(client, URI.create(url + "?page=0")).statusCode());
        assertEquals(400, get(client, URI.create(url + "?page=1&spaceId=other")).statusCode());
        assertEquals(400, client.send(write(URI.create(url + "?page=1")).header("Idempotency-Key", "other")
                .POST(data).build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        URI detail = URI.create(url + "/" + saved.get("id").asText());
        assertEquals(400, get(client, URI.create(detail + "?page=1")).statusCode());
        var patch = write(detail).header("Idempotency-Key", "edit-key");
        assertEquals(400, client.send(patch.method("PATCH", data).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        var ambiguous = patch.copy().header("If-Match", "1").header("If-Match", "2").build();
        assertEquals(400, client.send(ambiguous, HttpResponse.BodyHandlers.discarding()).statusCode());
        var updated = client.send(patch.header("If-Match", "1").build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, updated.statusCode());
        assertEquals(2, ConfigurationStore.JSON.readTree(updated.body()).get("revision").asInt());
        var versions = URI.create(detail + "/versions");
        assertEquals(2, ConfigurationStore.JSON.readTree(get(client, versions).body()).get("items").size());
        assertEquals(saved, ConfigurationStore.JSON.readTree(
                get(client, URI.create(versions + "/1")).body()));
        assertEquals(400, get(client, URI.create(url + "?spaceId=other")).statusCode());
    }

    private HttpRequest.Builder write(URI uri) {
        return HttpRequest.newBuilder(uri)
                .header("Origin", ORIGIN)
                .header("X-Studio-Request", "1")
                .header("Content-Type", "application/json");
    }

    private HttpResponse<String> get(HttpClient client, URI uri) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
