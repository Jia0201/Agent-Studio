package io.agentstudio.platform.resources;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.InternalModelAccess;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.net.*;
import java.net.http.*;
import java.util.*;

class ExecutionResourcesTest {

    @Test
    void savedModelAndInstructionSkillCompileWithPrivateVersionedCredentialResolution()
            throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(source);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    return null;
                });
        var accounts = new Accounts(db, true);
        var identity = accounts.bootstrap("19900000003", "Controlled-password-2026", "Test");
        var a =
                db.read(
                        c ->
                                Accounts.actor(
                                        Jdbc.one(
                                                c,
                                                Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                                                identity.get("userId"),
                                                identity.get("workspaceId")),
                                        ""));
        var resources = new Resources(db, new byte[32], Set.of("http://127.0.0.1:18107/v1"));
        var connection =
                ConfigurationStore.JSON.valueToTree(
                        resources.customConnection(
                                a,
                                ConfigurationStore.JSON.valueToTree(
                                        Map.of(
                                                "name",
                                                "Controlled",
                                                "protocol",
                                                "openai",
                                                "baseUrl",
                                                "http://127.0.0.1:18107/v1",
                                                "credentialAlias",
                                                "Fixture",
                                                "apiKey",
                                                "fixture-key-one"))));
        String providerId = connection.path("providerId").asText();
        String credentialId = connection.path("credentialId").asText();
        var fixed = db.read(c -> resources.get(c, a, "credential", credentialId, 1L, false));
        assertTrue(fixed.path("ciphertext").asText().startsWith("g2."));
        assertEquals("••••", fixed.path("mask").asText());
        assertEquals("fixture-key-one", resources.modelSecret(a, fixed, providerId));
        for (String field : List.of("versionId", "id", "providerId", "revision")) {
            ObjectNode swapped = fixed.deepCopy();
            swapped.put(field, 34);
            assertThrows(ConfigurationStore.Failure.class, () -> resources.modelSecret(a, swapped, providerId));
        }
        ObjectNode old = fixed.deepCopy();
        String scope = a.tenantId() + ":" + a.spaceId() + ":" + a.userId() + ":" + providerId;
        old.put("ciphertext", resources.encrypt("old-token", scope)).put("mask", "•••• oken");
        var refused = assertThrows(ConfigurationStore.Failure.class,
                () -> resources.modelSecret(a, old, providerId));
        assertEquals(409, refused.status);
        assertEquals("CREDENTIAL_UNAVAILABLE", refused.getMessage());
        var owner = Map.<String, Object>of("owner_id", a.userId(), "space_id", a.spaceId(),
                "tenant_id", a.tenantId(), "kind", "credential");
        ObjectNode oldBody = old.deepCopy();
        Resources.strip(oldBody);
        String body = Jdbc.json(oldBody);
        var previous = new HashMap<String, Object>(Map.of("resource_id", credentialId, "revision", 1L,
                "id", fixed.path("versionId").asText(), "body_json", body, "content_hash", ConfigurationStore.hash(body)));
        CredentialMigration.normalize(resources, owner, previous);
        ObjectNode migrated = (ObjectNode) ConfigurationStore.JSON.readTree((String) previous.get("body_json"));
        assertEquals("••••", migrated.path("mask").asText());
        assertTrue(migrated.path("ciphertext").asText().startsWith("g2."));
        assertFalse(migrated.toString().contains("old-token"));
        migrated.put("id", credentialId).put("revision", 1L).put("versionId", fixed.path("versionId").asText());
        assertEquals("old-token", resources.modelSecret(a, migrated, providerId));
        migrated.put("revision", 2L);
        assertThrows(ConfigurationStore.Failure.class, () -> resources.modelSecret(a, migrated, providerId));
        previous.put("body_json", body);
        assertThrows(ConfigurationStore.Failure.class,
                () -> CredentialMigration.normalize(resources, owner, previous));
        old.put("secret", "old-token").put("ciphertext", "old-token");
        assertFalse(Resources.publicView("credential", old).toString().contains("oken"));
        assertThrows(ConfigurationStore.Failure.class, () -> resources.modelSecret(a, old, providerId));
        var shortKey = resources.credential(a, null, ConfigurationStore.JSON.valueToTree(
                Map.of("providerId", providerId, "alias", "Short", "secret", "Z!9~")));
        assertFalse(shortKey.toString().contains("Z!9~"));
        assertFalse(shortKey.has("ciphertext"));
        resources.credential(a, shortKey.path("id").asText(),
                ConfigurationStore.JSON.createObjectNode().put("enabled", false));
        var history = db.read(c -> Jdbc.rows(c,
                "SELECT body_json FROM studio_res_version_view WHERE resource_id=?",
                shortKey.path("id").asText()));
        assertEquals(2, history.size());
        assertFalse(history.toString().contains("Z!9~"));
        assertNotEquals(history.get(0).get("body_json"), history.get(1).get("body_json"));
        assertThrows(ConfigurationStore.Failure.class, () -> resources.credential(a, null,
                ConfigurationStore.JSON.valueToTree(Map.of("providerId", providerId,
                        "alias", "bad key-duplicate", "secret", "key-duplicate"))));
        var deployment =
                resources.deployment(
                        a,
                        null,
                        ConfigurationStore.JSON.valueToTree(
                                Map.of(
                                        "name",
                                        "Controlled",
                                        "model",
                                        "controlled-model",
                                        "providerId",
                                        connection.path("providerId").asText(),
                                        "credentialId",
                                        connection.path("credentialId").asText(),
                                        "capabilities",
                                        Map.of(
                                                "operations",
                                                List.of("chat"),
                                                "parameters",
                                                List.of("temperature")),
                                        "parameters",
                                        Map.of("temperature", 0))));
        var skill =
                resources.agentResource(
                        a,
                        ConfigurationStore.JSON.valueToTree(
                                Map.of(
                                        "type",
                                        "skill",
                                        "name",
                                        "Order guidance",
                                        "manifest",
                                        Map.of(
                                                "name",
                                                "order_guidance",
                                                "description",
                                                "Use the order lookup",
                                                "instructions",
                                                "Always report the order status exactly.",
                                                "executionMode",
                                                "instruction_only",
                                                "scriptsDeclared",
                                                false))));
        var def = (ObjectNode) ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        var member = (ObjectNode) def.path("members").get(0);
        member.set("model", pin(deployment));
        member.put("systemPrompt", "You are a helpful assistant.");
        member.withArray("skills").add(pin(skill));
        var store =
                new ConfigurationStore(source)
                        .freezeWith(new ExecutionResources(resources)::freezeDefinition);
        var saved = store.save(a.principal(), null, null, "first", def);
        var compiler =
                new DefinitionCompiler(
                        ConfigurationStore.JSON.readTree(
                                "{\"environmentId\":\"test\",\"vaultIds\":[],\"models\":[],\"mcpBindings\":[]}"),
                        resources);
        // Rotation after the model version was saved does not silently change that version.
        resources.credential(
                a,
                connection.path("credentialId").asText(),
                ConfigurationStore.JSON.valueToTree(Map.of("secret", "fixture-key-two")));
        assertEquals(saved, store.save(a.principal(), null, null, "first", def));
        var next = store.save(a.principal(), saved.path("id").asText(), 1L, "second", def);
        assertEquals(
                "2",
                next.at("/definition/members/0/model/dependencies/credential/revision").asText());
        assertEquals(
                "1",
                saved.at("/definition/members/0/model/dependencies/credential/revision").asText());
        var compiled = compiler.compile(a.principal(), saved);
        String fingerprint = compiled.path("model").asText().substring(7);
        var bytes = new CompiledSnapshots(db).model(fingerprint);
        var modelPin = ConfigurationStore.JSON.readTree(bytes);
        assertEquals(1, modelPin.at("/source/credentialRevision").asInt());
        assertEquals(0, modelPin.at("/parameters/temperature").asInt(-1));
        assertFalse(bytes.contains("fixture-key"));
        assertEquals("workspace", compiled.at("/skills/0/type").asText());
        assertTrue(
                compiled.path("definitionFiles")
                        .path("skills/order_guidance/SKILL.md")
                        .asText()
                        .contains("Always report"));
        var enabled = new ArrayList<String>();
        for (var tool : compiled.at("/tools/0/configs"))
            if (tool.path("enabled").asBoolean()) enabled.add(tool.path("name").asText());
        assertEquals(List.of("load_skill_through_path"), enabled);
        assertFalse(compiled.at("/tools/0/defaultConfig/enabled").asBoolean(true));
        assertEquals(compiled, compiler.compile(a.principal(), saved));
        var execution = new ExecutionResources(resources);
        // The stored pin must still select the original credential after rotation.
        String original = execution.credential(modelPin);
        try (var timing = JdbcTiming.begin()) {
            assertTrue(original.equals(execution.credentialByFingerprint(fingerprint)));
            assertEquals(1, timing.statements());
        }
        assertEquals(404, assertThrows(ConfigurationStore.Failure.class,
                () -> execution.credentialByFingerprint("0".repeat(64))).status);
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String token = "controlled-resolver-token-123456789";
        http.createContext(
                "/internal/agent-models/", new InternalModelAccess(resources, token));
        http.start();
        try {
            var client = HttpClient.newHttpClient();
            var uri =
                    URI.create(
                            "http://127.0.0.1:"
                                    + http.getAddress().getPort()
                                    + "/internal/agent-models/"
                                    + fingerprint);
            assertEquals(
                    401,
                    client.send(
                                    HttpRequest.newBuilder(uri).GET().build(),
                                    HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            var request =
                    HttpRequest.newBuilder(uri)
                            .header("Authorization", "Bearer " + token)
                            .GET()
                            .build();
            var resolved = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resolved.statusCode());
            assertEquals(
                    "fixture-key-one",
                    ConfigurationStore.JSON.readTree(resolved.body()).path("apiKey").asText());
            var direct = HttpRequest.newBuilder(URI.create(uri + "/credential"))
                    .header("Authorization", "Bearer " + token).GET().build();
            var issued = client.send(direct, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, issued.statusCode());
            assertEquals("no-store", issued.headers().firstValue("Cache-Control").orElse(""));
            var payload = ConfigurationStore.JSON.readTree(issued.body());
            assertEquals(fingerprint, payload.path("fingerprint").asText());
            assertTrue(original.equals(payload.path("apiKey").asText()));
            resources.credential(
                    a,
                    connection.path("credentialId").asText(),
                    ConfigurationStore.JSON.valueToTree(Map.of("revoke", true)));
            assertEquals(
                    403, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(403, client.send(direct, HttpResponse.BodyHandlers.discarding()).statusCode());
            try (var timing = JdbcTiming.begin()) {
                assertEquals(403, assertThrows(ConfigurationStore.Failure.class,
                        () -> execution.credentialByFingerprint(fingerprint)).status);
                assertEquals(1, timing.statements());
            }
        } finally {
            http.stop(0);
        }
        var stranger =
                new WorkspacePrincipal(a.tenantId(), a.spaceId(), UUID.randomUUID().toString());
        assertThrows(ConfigurationStore.Failure.class, () -> compiler.compile(stranger, saved));
    }

    private static JsonNode pin(JsonNode resource) {
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("id", resource.path("id").asText())
                .put("revision", resource.path("revision").asText());
    }
}
