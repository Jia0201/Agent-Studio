package io.agentstudio.platform.identity;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.applications.AgentApiKeys;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.*;

import java.net.URLEncoder;
import java.util.*;

class AgentKeyRoutesTest extends AccountHttpFixture {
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
        String request = Jdbc.id();
        var body = Map.of("name", "网页调用", "applicationIds", List.of(app), "expiresInDays", 30);
        assertEquals(400, call("POST", "/agent-api-keys", body).statusCode());
        var first = call("POST", "/agent-api-keys", body, true, request);
        assertEquals(201, first.statusCode());
        var created = ok(first);
        var replay = call("POST", "/agent-api-keys", body, true, request);
        assertEquals(200, replay.statusCode());
        assertFalse(ok(replay).has("secret"));
        String receipt = "/agent-api-keys/requests/" + request + "?operation=create";
        assertEquals(ok(replay), ok(call("GET", receipt, null)));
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
        var listed = call("GET", "/agent-api-keys?status=active", null);
        String appName = ok(call("GET", "/agent-api-keys/options", null)).at("/items/0/name").asText();
        assertEquals(appName, ok(listed).at("/items/0/applicationNames").path(app).asText());
        var query = URLEncoder.encode(appName, java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(1, ok(call("GET", "/agent-api-keys?search=" + query, null)).path("total").asInt());
        assertEquals(400, call("GET", "/agent-api-keys/options?pageSize=10", null).statusCode());
        assertEquals(ok(replay), ok(call("GET", "/agent-api-keys/" + id, null)));
        String updateKey = Jdbc.id();
        var changes = Map.of("requestsPerSecond", 40, "revision", 1);
        var changed = ok(call("PUT", "/agent-api-keys/" + id + "/rate-limit", changes, true, updateKey));
        assertEquals(40, changed.path("requestsPerSecond").asInt());
        assertEquals(changed, ok(call("GET", "/agent-api-keys/requests/" + updateKey + "?operation=rate-limit", null)));
        assertEquals(404, call("GET", "/agent-api-keys/requests/" + updateKey + "?operation=create", null).statusCode());
        assertEquals(400, call("GET", "/agent-api-keys/requests/" + updateKey, null).statusCode());
        assertEquals(409, call("PUT", "/agent-api-keys/" + id + "/rate-limit", changes, true, Jdbc.id()).statusCode());
        String path = "/agent-api-keys/" + id;
        var edit = Map.of("revision", 2, "name", "长期调用", "applicationIds", List.of(app),
                "expiresInDays", 0, "requestsPerSecond", 50);
        assertEquals(400, call("PUT", path, edit).statusCode());
        String editKey = Jdbc.id();
        var edited = ok(call("PUT", path, edit, true, editKey));
        assertTrue(edited.path("expiresAt").isNull());
        assertEquals(edited, ok(call("GET", path, null)));
        assertEquals(edited, ok(call("GET", "/agent-api-keys/requests/" + editKey + "?operation=update", null)));
        assertEquals(50, keys.authorizeStream(secret, actor.spaceId(), app).requestsPerSecond());
        assertFalse(edited.has("secret") || edited.has("secretHash"));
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
        assertEquals(404, call("DELETE", path + "/record", null).statusCode());
        assertEquals(404, call("PUT", path, edit, true, Jdbc.id()).statusCode());
        assertEquals(404, call("POST", "/agent-api-keys", body, true, request).statusCode());
        assertEquals(404, call("GET", receipt, null).statusCode());
        assertEquals(404, call("GET", "/agent-api-keys/" + id, null).statusCode());
        client = ownerClient;
        cookies = ownerCookies;
        var revoked = ok(call("DELETE", "/agent-api-keys/" + id, null));
        assertEquals(409, call("PUT", path, edit, true, Jdbc.id()).statusCode());
        var archiveEdit = Map.of("revision", revoked.path("revision").asInt(), "name", "已停用",
                "applicationIds", List.of(app), "expiresInDays", 0, "requestsPerSecond", 10);
        var archived = ok(call("PUT", path, archiveEdit, true, Jdbc.id()));
        assertTrue(archived.path("expiresAt").isNull());
        assertEquals("已停用", archived.path("name").asText());
        assertEquals(revoked.path("revokedAt"), archived.path("revokedAt"));
        assertEquals(401, assertThrows(ConfigurationStore.Failure.class,
                () -> keys.authorize(secret, actor.spaceId(), app)).status);
        assertEquals(1, ok(call("GET", "/agent-api-keys?status=revoked", null)).path("total").asInt());
        assertEquals(0, ok(call("GET", "/agent-api-keys?status=active", null)).path("total").asInt());
        var deleted = ok(call("DELETE", path + "/record", null));
        assertTrue(new ContractValidator("agent-api-key-directory.v1.schema.json", "deletedKey").valid(deleted));
        assertEquals(id, deleted.path("id").asText());
        assertEquals(404, call("GET", path, null).statusCode());
        assertEquals(0, ok(call("GET", "/agent-api-keys", null)).path("total").asInt());
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> keys.authorize(secret, actor.spaceId(), app));
    }

    @Test
    void directoriesFilterBeforePagingAndKeepExactTotalsOnEmptyPages() throws Exception {
        var actor = accounts.authenticate(session());
        var principal = new WorkspacePrincipal(actor.tenantId(), actor.spaceId(), actor.userId());
        var configs = new ConfigurationStore(db.source, db.schema);
        var keys = new AgentApiKeys(resources);
        for (int index = 0; index < 13; index++) {
            var app = configs.save(principal, null, null, Jdbc.id(),
                    ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION));
            var input = Map.of("name", "Item " + index, "applicationIds", List.of(app.path("id").asText()),
                    "expiresInDays", 30);
            keys.create(actor, Jdbc.id(), Jdbc.node(input));
        }
        String schema = "agent-api-key-directory.v1.schema.json";
        for (var path : List.of("/agent-api-keys", "/agent-api-keys/options")) {
            var contract = new ContractValidator(schema, path.endsWith("options") ? "optionPage" : "keyPage");
            var first = ok(call("GET", path, null));
            var second = ok(call("GET", path + "?page=2&pageSize=12", null));
            var last = ok(call("GET", path + "?page=3&pageSize=12", null));
            assertTrue(contract.valid(first) && contract.valid(second) && contract.valid(last));
            assertEquals(12, first.path("items").size());
            assertEquals(1, second.path("items").size());
            assertEquals(13, last.path("total").asInt());
            assertTrue(last.path("items").isEmpty());
            for (var firstRow : first.path("items"))
                assertNotEquals(firstRow.path("id"), second.at("/items/0/id"));
            assertEquals(400, call("GET", path + "?page=100001", null).statusCode());
            assertEquals(400, call("GET", path + "?unexpected=true", null).statusCode());
        }
        var selected = ok(call("GET", "/agent-api-keys?status=active&search=item%2012", null));
        assertEquals(1, selected.path("total").asInt());
        ok(call("DELETE", "/agent-api-keys/" + selected.at("/items/0/id").asText(), null));
        assertEquals(1, ok(call("GET", "/agent-api-keys?status=revoked", null)).path("total").asInt());
        assertEquals(12, ok(call("GET", "/agent-api-keys?status=active", null)).path("total").asInt());
    }
}
