package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ResourceHeads;
import io.agentstudio.platform.resources.WorkspaceTools;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class WorkspaceToolsTest {
    @Test
    void knowledgePageUsesDisplayNamesButBindsTheBaseRevisionWithoutDocuments() throws Exception {
        var fixture = BuilderRuntimeTest.fixture();
        var actor = fixture.actor();
        var resources = fixture.resources();
        String id = fixture.db().tx(c -> {
            var body = JSON.createObjectNode().put("name", "旧资料").put("description", "private");
            String key = resources.save(c, actor, "knowledge-workspace", null, body, null).path("id").asText();
            String detail = "kbm-" + key;
            long now = System.currentTimeMillis();
            ResourceHeads.insert(c, actor, "knowledge-details", detail, now, null);
            resources.writeVersion(c, actor.userId(), "knowledge-details", java.util.UUID.randomUUID().toString(),
                    detail, 1, JSON.writeValueAsString(body.put("name", "账户_100%规则").put("revision", "9")), now);
            for (int i = 0; i < 12; i++)
                resources.save(c, actor, "knowledge-base", null, body.put("name", "账户规则" + i), null);
            return key;
        });
        var tools = new WorkspaceTools(resources);
        var scope = JSON.createObjectNode().put("tenantId", actor.tenantId())
                .put("workspaceId", actor.spaceId()).put("userId", actor.userId());
        var request = scope.deepCopy().put("tool", "studio_list_knowledge");
        var args = request.putObject("arguments").put("query", "账户").put("page", 2);
        var second = tools.read(scope, request);
        assertEquals(13, second.get("total").asInt());
        assertEquals(1, second.get("items").size());
        args.put("query", "_100%").put("page", 1);
        var result = tools.read(scope, request);
        assertEquals(1, result.get("total").asInt());
        assertEquals(JSON.createObjectNode().put("name", "账户_100%规则").put("id", id).put("revision", "1"),
                result.at("/items/0"));
        args.put("query", "旧资料");
        assertEquals(0, tools.read(scope, request).get("total").asInt());
    }

    @Test
    void modelChoosesTheDirectoryButCannotChooseItsOwner() throws Exception {
        var contract = new ContractValidator("workspace-tools.v1.schema.json");
        var cases = JSON.readTree(Path.of("../studio-contracts/fixtures/workspace-tools.json").toFile());
        cases.get("valid").forEach(input -> assertTrue(contract.valid(input)));
        cases.get("invalid").forEach(input -> assertFalse(contract.valid(input)));

        var fixture = BuilderRuntimeTest.fixture();
        var owner = fixture.actor().principal();
        var scope = JSON.createObjectNode().put("tenantId", owner.tenantId())
                .put("workspaceId", owner.workspaceId()).put("userId", owner.userId());
        var tools = new WorkspaceTools(fixture.resources());
        var request = scope.deepCopy();
        request.putObject("arguments");
        var manifest = BuiltinAgent.AGENT.files().path(".studio-workspace-tools-v1").asText();
        assertEquals("skills,mcp,prompts,models,cards,knowledge", manifest);
        assertFalse(BuiltinAgent.CARD.files().has(".studio-workspace-tools-v1"));
        assertFalse(BuiltinAgent.SKILL.files().has(".studio-workspace-tools-v1"));
        for (String directory : manifest.split(",")) {
            String name = "studio_list_" + directory;
            request.put("tool", name);
            assertTrue(contract.valid(request));
            var result = tools.read(scope, request);
            assertTrue(result.get("items").isArray());
            if (name.equals("studio_list_models")) {
                assertEquals(1, result.get("total").asInt());
                assertEquals(fixture.deployment(), result.at("/items/0/deploymentId").asText());
                assertFalse(result.toString().contains("credential"));
                assertFalse(result.toString().contains("fixture-key-only"));
            }
        }
        request.put("userId", "other");
        assertThrows(ConfigurationStore.Failure.class, () -> tools.read(scope, request));
    }
}
