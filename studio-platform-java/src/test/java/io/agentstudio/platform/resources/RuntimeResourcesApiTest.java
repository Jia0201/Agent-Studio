package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.util.*;

class RuntimeResourcesApiTest {
    Jdbc db;
    Resources resources;
    Accounts.Actor actor;
    RuntimeResourcesApi api;
    String id;

    @BeforeEach
    void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    return null;
                });
        var ids =
                new Accounts(db, true)
                        .bootstrap("19900000809", "Controlled-resource-test", "Resource test");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Resource test",
                        "19900000809",
                        "Test");
        resources = new Resources(db, new byte[32], Set.of());
        api = new RuntimeResourcesApi(resources);
        id =
                resources
                        .agentResource(
                                actor,
                                node(
                                        Map.of(
                                                "type",
                                                "skill",
                                                "name",
                                                "Instruction",
                                                "manifest",
                                                manifest("First"))))
                        .path("id")
                        .asText();
    }

    ObjectNode manifest(String content) {
        return plainManifest(content)
                .put("executionMode", "instruction_only")
                .put("scriptsDeclared", false);
    }

    ObjectNode plainManifest(String content) {
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("name", "controlled_instruction")
                .put("description", "")
                .put("instructions", content);
    }

    private static void assertUnified(JsonNode skill) {
        assertEquals("skill", skill.path("type").asText());
        for (String key : List.of("skillType", "executionMode", "scriptsDeclared", "legacyDigestLabel")) {
            assertFalse(skill.has(key));
            assertFalse(skill.path("manifest").has(key));
        }
    }

    @Test
    void plainAndLegacyInputsSaveOnlyTheUnifiedManifest() throws Exception {
        var created = resources.agentResource(actor, node(Map.of(
                "type", "skill", "name", "示例", "manifest", plainManifest("One"))));
        assertUnified(created);
        var updated = api.update(actor, id, node(Map.of(
                "expectedRevision", 1, "manifest", plainManifest("Two"))));
        assertUnified(updated);
        for (long revision : List.of(1L, 2L)) {
            var raw = db.read(c -> resources.get(c, actor, "agent-resource", id, revision, false));
            assertUnified(raw);
        }
    }

    @Test
    void renamingAnOlderInlineSkillPreservesItsContentAndOriginalRevision() throws Exception {
        var body = node(Map.of("type", "skill", "name", "旧名称", "manifest", manifest("Keep"),
                "executionMode", "instruction_only", "scriptsDeclared", false));
        var saved = db.tx(c -> resources.save(c, actor, "agent-resource", null, body, null));
        String legacy = saved.path("id").asText();
        var renamed = api.update(actor, legacy, node(Map.of("name", "新名称", "expectedRevision", 1)));
        assertUnified(renamed);
        assertEquals(plainManifest("Keep"), renamed.path("manifest"));
        var raw = db.read(c -> resources.get(c, actor, "agent-resource", legacy, 1L, false));
        assertEquals(saved.path("contentHash"), raw.path("contentHash"));
        assertEquals(manifest("Keep"), raw.path("manifest"));
    }

    @Test
    void historicalMarkersRemainInStorageOnlyAndCannotDetachAnArchive() throws Exception {
        var old = manifest("Historic").put("legacyDigestLabel", "instruction")
                .put("workspaceArchiveHash", "fixed");
        var body = node(Map.of("type", "skill", "name", "包", "manifest", old,
                "executionMode", "instruction_only", "scriptsDeclared", false));
        var stored = db.tx(c -> resources.save(c, actor, "agent-resource", null, body, null));
        String archive = stored.path("id").asText();
        assertUnified(api.detail(actor, archive, null));
        assertUnified(api.detail(actor, archive, 1L));
        assertUnified(node(resources.versions(actor, "agent-resource", archive)).at("/items/0"));
        var items = resources.privateLists(WorkspaceScope.member(actor), "agent-resource");
        assertEquals(2, items.get("agent-resource").size());
        items.get("agent-resource").forEach(RuntimeResourcesApiTest::assertUnified);
        var edit = node(Map.of("expectedRevision", 1, "manifest", plainManifest("Replacement")));
        assertEquals(409, assertThrows(ConfigurationStore.Failure.class,
                () -> api.update(actor, archive, edit)).status);
        var fixed = db.read(c -> resources.get(c, actor, "agent-resource", archive, null, false));
        assertEquals(stored.path("contentHash"), fixed.path("contentHash"));
        assertEquals(old, fixed.path("manifest"));
    }

    @Test
    void malformedLegacyFlagsAndRuntimeFieldsNeverCreateOrReplaceResources() throws Exception {
        for (var bad : List.of(
                plainManifest("Bad").put("executionMode", "unknown"),
                plainManifest("Bad").putNull("executionMode"),
                plainManifest("Bad").put("scriptsDeclared", true),
                plainManifest("Bad").put("scriptsDeclared", "false"),
                plainManifest("Bad").putNull("scriptsDeclared"),
                plainManifest("Bad").put("entrypoint", "main.py"),
                plainManifest("Bad").put("policyVersionId", "other"),
                plainManifest("Bad").put("packageHash", "untrusted"),
                plainManifest("Bad").put("legacyDigestLabel", "script"),
                plainManifest("Bad").put("extra", true))) {
            var create = node(Map.of("type", "skill", "name", "无效", "manifest", bad));
            var replace = node(Map.of("expectedRevision", 1, "manifest", bad));
            assertEquals(400, assertThrows(ConfigurationStore.Failure.class,
                    () -> resources.agentResource(actor, create)).status);
            assertEquals(400, assertThrows(ConfigurationStore.Failure.class,
                    () -> api.update(actor, id, replace)).status);
        }
        assertEquals(1, resources.list(actor, "agent-resource").size());
        assertEquals(1, api.detail(actor, id, null).path("revision").asInt());
    }

    @Test
    void updateCreatesNewVersionAndHistoryRetainsOriginalFixedContent() throws Exception {
        var old = api.detail(actor, id, null);
        var saved =
                api.update(
                        actor,
                        id,
                        node(
                                Map.of(
                                        "expectedRevision",
                                        1,
                                        "name",
                                        "Updated",
                                        "manifest",
                                        manifest("Second"))));
        assertEquals(2, saved.path("currentRevision").asInt());
        assertNotEquals(old.path("versionId"), saved.path("versionId"));
        assertEquals("First", api.detail(actor, id, 1L).at("/manifest/instructions").asText());
        assertEquals("Second", api.detail(actor, id, null).at("/manifest/instructions").asText());
        assertEquals(2, node(resources.versions(actor, "agent-resource", id)).path("items").size());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.update(
                                                actor,
                                                id,
                                                node(
                                                        Map.of(
                                                                "expectedRevision",
                                                                1,
                                                                "name",
                                                                "Stale"))))
                        .status);
    }

    @Test
    void ownerScopeAndInstructionOnlyBoundaryCannotBeBypassed() throws Exception {
        var stranger =
                new Accounts.Actor(
                        UUID.randomUUID().toString(),
                        actor.spaceId(),
                        actor.tenantId(),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Other",
                        "19900000999",
                        "Test");
        assertEquals(
                404,
                assertThrows(ConfigurationStore.Failure.class, () -> api.detail(stranger, id, null))
                        .status);
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.update(
                                                stranger,
                                                id,
                                                node(
                                                        Map.of(
                                                                "expectedRevision",
                                                                1,
                                                                "name",
                                                                "Stolen"))))
                        .status);
        var script = manifest("code");
        script.put("executionMode", "sandbox").put("scriptsDeclared", true);
        assertEquals(
                400,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.update(
                                                actor,
                                                id,
                                                node(
                                                        Map.of(
                                                                "expectedRevision",
                                                                1,
                                                                "manifest",
                                                                script))))
                        .status);
        assertEquals(1, api.detail(actor, id, null).path("revision").asInt());
    }
}
