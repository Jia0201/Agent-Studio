package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.WorkspaceTools;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

class WorkspaceToolsTest {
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
        for (String name : List.of("studio_list_skills", "studio_list_mcp", "studio_list_prompts", "studio_list_models")) {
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
