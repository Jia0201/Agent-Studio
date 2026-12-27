package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

class SkillWorkspaceDeletionTest {
    private final SkillWorkspaceApiTest fixture = new SkillWorkspaceApiTest();
    private SkillWorkspaceApi api;
    private Accounts.Actor actor;
    private Jdbc db;

    @BeforeEach
    void setup() throws Exception {
        fixture.setup();
        api = fixture.api;
        actor = fixture.fixture.actor;
        db = fixture.fixture.db;
    }

    private String create() throws Exception {
        return fixture.save(fixture.doc("instruction"), "new").get("id").asText();
    }

    private JsonNode item() throws Exception {
        return api.list(actor, 1, 12, "", "all").at("/items/0");
    }

    private String legacy() throws Exception {
        return api.resources.agentResource(actor, node(Map.of("type", "skill", "name", "legacy",
                "manifest", Map.of("name", "legacy", "instructions", "Existing instructions",
                        "executionMode", "instruction_only", "scriptsDeclared", false)))).get("id").asText();
    }

    @Test
    void legacyCreationTimeSurvivesFirstEditAndPublication() throws Exception {
        var id = legacy();
        var created = Instant.parse("2025-03-01T13:28:31Z");
        db.tx(c -> update(c, "UPDATE studio_res_item_view SET created_at=? WHERE id=?",
                created.toEpochMilli(), id));
        assertEquals(created.toString(), item().get("createdAt").asText());
        var doc = SkillWorkspaceApi.extract(api.detail(actor, id));
        doc.put("expectedRevision", "0").put("basePublishedRevision", "1").put("description", "New draft");
        api.save(actor, id, doc, "edit");
        assertEquals(created.toString(), item().get("createdAt").asText());
        api.publish(actor, id, fixture.pubInput(api.detail(actor, id)), "publish");
        assertEquals(created.toString(), item().get("createdAt").asText());
    }

    @Test
    void publishedOnlySkillRequiresExactVersionAndDoesNotNeedADraft() throws Exception {
        String id = legacy();
        assertEquals("0", item().path("draftRevision").asText());
        assertEquals(409, assertThrows(Failure.class, () -> api.delete(actor, id, 1, 1, "delete")).status);
        assertTrue(api.delete(actor, id, 0, 1, "delete").path("ok").asBoolean());
        assertEquals(404, assertThrows(Failure.class, () -> api.detail(actor, id)).status);
        assertTrue(item().isMissingNode());
    }

    @Test
    void draftDeletionChecksOwnerTenantSpaceAndReplaysOnlyAnIdenticalRequest() throws Exception {
        String id = create();
        for (int scope = 0; scope < 3; scope++) {
            var other = new Accounts.Actor(scope == 0 ? "other" : actor.userId(),
                    scope == 1 ? "other" : actor.spaceId(), scope == 2 ? "other" : actor.tenantId(),
                    "admin", "admin", true, "", "", "", "");
            var denied = assertThrows(Failure.class, () -> api.delete(other, id, 1, 0, "deny"));
            assertTrue(denied.status == 403 || denied.status == 404);
        }
        assertEquals(409, assertThrows(Failure.class, () -> api.delete(actor, id, 1, 1, "delete")).status);
        var receipt = api.delete(actor, id, 1, 0, "delete");
        assertTrue(receipt.path("ok").asBoolean());
        assertEquals(receipt, api.delete(actor, id, 1, 0, "delete"));
        assertEquals("IDEMPOTENCY_CONFLICT",
                assertThrows(Failure.class, () -> api.delete(actor, id, 2, 0, "delete")).getMessage());
        assertEquals(404, assertThrows(Failure.class, () -> api.delete(actor, id, 1, 0, "new-delete")).status);
        assertTrue(item().isMissingNode());
    }

    @Test
    void agentPinsBlockDeletionAndRetiredSkillsCannotBeRebound() throws Exception {
        String id = create();
        var created = item().get("createdAt");
        api.publish(actor, id, fixture.pubInput(api.detail(actor, id)), "publish");
        assertEquals(created, item().get("createdAt"));
        assertEquals(409, assertThrows(Failure.class, () -> api.delete(actor, id, 2, 0, "delete")).status);
        assertEquals(409, assertThrows(Failure.class, () -> api.delete(actor, id, 1, 1, "delete")).status);
        var configs = new ConfigurationStore(db);
        var definition = AgentPublicationsTest.definition("Scoped Skill");
        ((ObjectNode) definition.at("/members/0")).withArray("skills").addObject()
                .put("id", id).put("revision", "1");
        var saved = configs.save(actor.principal(), null, null, "bind", definition);
        var blocked = assertThrows(Failure.class, () -> api.delete(actor, id, 2, 1, "delete"));
        assertEquals(409, blocked.status);
        assertEquals("SKILL_IN_USE", blocked.getMessage());
        assertEquals("2", item().path("draftRevision").asText());
        assertEquals(1, api.history(actor, id, null).path("items").size());

        configs.save(actor.principal(), saved.get("id").asText(), 1L, "unbind",
                AgentPublicationsTest.definition("Scoped Skill"));
        var receipt = api.delete(actor, id, 2, 1, "delete");
        assertEquals(receipt, api.delete(actor, id, 2, 1, "delete"));
        assertTrue(item().isMissingNode());
        assertEquals(404, assertThrows(Failure.class, () -> api.detail(actor, id)).status);
        assertEquals(409, assertThrows(Failure.class,
                () -> configs.save(actor.principal(), null, null, "rebind", definition)).status);
        db.read(c -> {
            String draft = SkillWorkspaceApi.draftId(id);
            assertEquals(2, rows(c, "SELECT id FROM studio_res_item_view WHERE id IN (?,?) AND deleted=TRUE",
                    id, draft).size());
            assertEquals(3, rows(c, "SELECT id FROM studio_res_version_view WHERE resource_id IN (?,?)",
                    id, draft).size());
            assertEquals(2, rows(c, "SELECT id FROM studio_iam_audit_view WHERE target_id IN (?,?)"
                    + " AND action IN ('skill-workspace.deleted','agent-resource.deleted')", id, draft).size());
            return null;
        });
    }
}
