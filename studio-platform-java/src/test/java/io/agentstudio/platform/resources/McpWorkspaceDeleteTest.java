package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.update;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class McpWorkspaceDeleteTest {
    private final McpWorkspaceTest fixture = new McpWorkspaceTest();

    @BeforeEach
    void setup() throws Exception {
        fixture.setup();
    }

    @Test
    void draftDeletionHonoursOwnerTenantSpaceRevisionAndReplay() throws Exception {
        String id = fixture.create("http");
        var owner = fixture.owner;
        var service = fixture.workspaces;
        for (int scope = 0; scope < 3; scope++) {
            var other = new Accounts.Actor(
                    scope == 0 ? "other" : owner.userId(),
                    scope == 1 ? "other" : owner.spaceId(),
                    scope == 2 ? "other" : owner.tenantId(),
                    "admin", "admin", true, "", "", "", "");
            var denied = assertThrows(Failure.class, () -> service.delete(other, id, 1, "deny"));
            assertTrue(denied.status == 403 || denied.status == 404);
        }
        assertEquals(409, assertThrows(Failure.class, () -> service.delete(owner, id, 2, "stale")).status);
        var receipt = service.delete(owner, id, 1, "delete");
        assertTrue(receipt.path("deleted").asBoolean());
        assertEquals(receipt, service.delete(owner, id, 1, "delete"));
        assertEquals(404, assertThrows(Failure.class, () -> service.detail(owner, id)).status);
        assertEquals(0, service.list(owner, "", 1, 12).path("total").asInt());
    }

    @Test
    void staticMcpCanUseUuidButMustMatchAuthorizedScopeAndRevision() throws Exception {
        var owner = fixture.owner.principal();
        var catalog = ConfigurationStore.JSON.createObjectNode();
        var id = java.util.UUID.randomUUID().toString();
        var entry = catalog.putArray("mcpBindings").addObject().put("id", id).put("revision", "3")
                .put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId()).put("userId", owner.userId());
        var compiler = new DefinitionCompiler(catalog, fixture.resources);
        var store = new ConfigurationStore(fixture.db);
        store.staticMcp(compiler::hasStaticMcp);
        var definition = AgentPublicationsTest.definition("静态 MCP");
        var pin = ((ObjectNode) definition.at("/members/0")).withArray("mcpBindings").addObject()
                .put("id", id).put("revision", "3");
        assertFalse(store.save(owner, null, null, "matching", definition).path("id").asText().isBlank());
        pin.put("revision", "4");
        assertThrows(Failure.class, () -> store.save(owner, null, null, "wrong-version", definition));
        pin.put("revision", "3");
        entry.put("userId", "other");
        assertThrows(Failure.class, () -> store.save(owner, null, null, "other-user", definition));
        entry.put("userId", owner.userId()).put("applicationId", "other");
        assertThrows(Failure.class, () -> store.save(owner, null, null, "other-agent", definition));
    }

    @Test
    void boundMcpIsProtectedUntilUnboundThenBothResourcesAreRetired() throws Exception {
        String id = fixture.create("http");
        var owner = fixture.owner;
        var service = fixture.workspaces;
        fixture.discover(id);
        var result = service.publish(owner, id, fixture.expected(id), "publish");
        String resource = result.at("/publication/resourceId").asText();
        long revision = result.at("/draft/revision").asLong();
        fixture.db.tx(c -> {
            update(c, """
                    INSERT INTO studio_agent_app(tenant_id,space_id,agent_id,current_revision,created_by)
                    VALUES (?,?,'agent',1,?)
                    """, owner.tenantId(), owner.spaceId(), owner.userId());
            update(c, """
                    INSERT INTO studio_agent_binding(tenant_id,space_id,agent_id,revision,member_key,
                                binding_type,resource_id,resource_revision,ordinal_no)
                    VALUES (?,?,'agent',1,'member','mcpBindings',?,'1',0)
                    """, owner.tenantId(), owner.spaceId(), resource);
            return null;
        });
        var blocked = assertThrows(Failure.class, () -> service.delete(owner, id, revision, "blocked"));
        assertEquals("MCP_WORKSPACE_IN_USE", blocked.getMessage());
        assertEquals(revision, Long.parseLong(fixture.revision(id)));
        fixture.db.tx(c -> update(c, """
                UPDATE studio_agent_app SET current_revision=2 WHERE tenant_id=? AND space_id=? AND agent_id='agent'
                """, owner.tenantId(), owner.spaceId()));
        assertTrue(service.delete(owner, id, revision, "delete").path("deleted").asBoolean());
        assertEquals(404, assertThrows(Failure.class, () -> fixture.db.read(
                c -> fixture.resources.get(c, owner, "agent-resource", resource, null, false))).status);
        assertEquals(0, service.list(owner, "", 1, 12).path("total").asInt());
    }
}
