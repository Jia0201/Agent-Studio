package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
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
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("name", "controlled_instruction")
                .put("description", "")
                .put("instructions", content)
                .put("executionMode", "instruction_only")
                .put("scriptsDeclared", false);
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
