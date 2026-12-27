package io.agentstudio.platform.http;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.McpWorkspaceApi;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillWorkspaceApi;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

class DirectoryRoutesAgentResourcesTest {

    @Test
    void filtersOutOrphanAndDeletedWorkspaceMcpAndSkillResources() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    c.createStatement().execute(io.agentstudio.platform.persistence.H2Json.INSTALL);
                    return null;
                });
        var ids =
                new Accounts(db, true)
                        .bootstrap("19900000991", "P!" + UUID.randomUUID(), "Dir test");
        var actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Dir test",
                        "19900000991",
                        "Test");
        var resources = new Resources(db, new byte[32], Set.of());
        var scope = WorkspaceScope.member(actor);

        // 1. Live published MCP (backed by active mcp-workspace)
        JsonNode liveMcpRes =
                db.tx(
                        c ->
                                resources.save(
                                        c,
                                        actor,
                                        "agent-resource",
                                        null,
                                        ConfigurationStore.JSON.valueToTree(
                                                Map.of("type", "mcp", "name", "Live MCP")),
                                        null));
        db.tx(
                c ->
                        resources.save(
                                c,
                                actor,
                                "mcp-workspace",
                                null,
                                ConfigurationStore.JSON.valueToTree(
                                        Map.of(
                                                "name", "Live MCP",
                                                "configuration",
                                                        Map.of(
                                                                "name", "Live MCP",
                                                                "sourceType", "remote_mcp"),
                                                "publication",
                                                        Map.of(
                                                                "resourceId",
                                                                liveMcpRes.path("id").asText()))),
                                null));

        // 2. Orphan legacy MCP (no mcp-workspace)
        db.tx(
                c ->
                        resources.save(
                                c,
                                actor,
                                "agent-resource",
                                null,
                                ConfigurationStore.JSON.valueToTree(
                                        Map.of("type", "mcp", "name", "Legacy Orphan MCP")),
                                null));

        // 3. Deleted-workspace MCP (mcp-workspace soft-deleted)
        JsonNode deletedMcpRes =
                db.tx(
                        c ->
                                resources.save(
                                        c,
                                        actor,
                                        "agent-resource",
                                        null,
                                        ConfigurationStore.JSON.valueToTree(
                                                Map.of("type", "mcp", "name", "Deleted WS MCP")),
                                        null));
        JsonNode deletedMcpWs =
                db.tx(
                        c ->
                                resources.save(
                                        c,
                                        actor,
                                        "mcp-workspace",
                                        null,
                                        ConfigurationStore.JSON.valueToTree(
                                                Map.of(
                                                        "name", "Deleted WS MCP",
                                                        "configuration",
                                                                Map.of(
                                                                        "name", "Deleted WS MCP",
                                                                        "sourceType", "remote_mcp"),
                                                        "publication",
                                                                Map.of(
                                                                        "resourceId",
                                                                        deletedMcpRes
                                                                                .path("id")
                                                                                .asText()))),
                                        null));
        db.tx(
                c -> {
                    Jdbc.update(
                            c,
                            "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?",
                            deletedMcpWs.path("id").asText());
                    return null;
                });

        // 4. Live published Skill (backed by active skill-workspace) + orphan Skill
        JsonNode liveSkillRes =
                db.tx(
                        c ->
                                resources.save(
                                        c,
                                        actor,
                                        "agent-resource",
                                        null,
                                        ConfigurationStore.JSON.valueToTree(
                                                Map.of("type", "skill", "name", "Live Skill")),
                                        null));
        db.tx(
                c ->
                        resources.save(
                                c,
                                actor,
                                "skill-workspace",
                                null,
                                ConfigurationStore.JSON.valueToTree(
                                        Map.of(
                                                "name", "Live Skill",
                                                "skillId", liveSkillRes.path("id").asText())),
                                null));
        db.tx(
                c ->
                        resources.save(
                                c,
                                actor,
                                "agent-resource",
                                null,
                                ConfigurationStore.JSON.valueToTree(
                                        Map.of("type", "skill", "name", "Legacy Orphan Skill")),
                                null));

        // 5. Memory resource (always retained)
        db.tx(
                c ->
                        resources.save(
                                c,
                                actor,
                                "agent-resource",
                                null,
                                ConfigurationStore.JSON.valueToTree(
                                        Map.of("type", "memory", "name", "Project Memory")),
                                null));

        var routes =
                new DirectoryRoutes(
                        resources,
                        null,
                        null,
                        null,
                        null,
                        null,
                        new SkillWorkspaceApi(resources, null, null),
                        new McpWorkspaceApi(null),
                        null);
        var visible = routes.activeAgentResources(scope);
        var names =
                visible.stream().map(n -> n.path("name").asText()).collect(Collectors.toSet());
        assertEquals(Set.of("Live MCP", "Live Skill", "Project Memory"), names);
    }
}
