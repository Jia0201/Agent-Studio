package io.agentstudio.platform.compilation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

class CompiledTeamDefinitionTest {
    @TempDir Path pins;

    private ObjectNode definition() throws Exception {
        var def = (ObjectNode) ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        var root = (ObjectNode) def.path("members").get(0);
        root.put("systemPrompt", "Coordinate only as needed");
        root.set(
                "model",
                ConfigurationStore.JSON.valueToTree(Map.of("id", "root", "revision", "1")));
        var child = root.deepCopy();
        child.put("key", "worker").put("name", "Orders").put("systemPrompt", "Return order status");
        child.set(
                "model",
                ConfigurationStore.JSON.valueToTree(Map.of("id", "worker", "revision", "1")));
        child.putObject("parameters").put("temperature", 0.7);
        child.withArray("mcpBindings").addObject().put("id", "orders").put("revision", "7");
        root.withArray("allowTargets").add("worker");
        def.withArray("members").add(child);
        return def;
    }

    @Test
    void everyMemberPinsOwnModelAndToolsAndOldCompilationRemainsFixed() throws Exception {
        var principal = new WorkspacePrincipal("t", "w", "u");
        var resources = ConfigurationStore.JSON.createObjectNode();
        resources.putArray("vaultIds");
        for (String id : List.of("root", "worker")) {
            var model =
                    resources
                            .withArray("models")
                            .addObject()
                            .put("id", id)
                            .put("revision", "1")
                            .put("tenantId", "t")
                            .put("workspaceId", "w")
                            .put("userId", "u");
            model.putObject("configuration")
                    .put("modelName", id)
                    .put("credentialRef", id + "-credential");
        }
        resources
                .putArray("mcpBindings")
                .addObject()
                .put("id", "orders")
                .put("revision", "7")
                .put("tenantId", "t")
                .put("workspaceId", "w")
                .put("userId", "u")
                .put("url", "http://controlled-mcp.invalid")
                .putArray("tools")
                .add("lookup_order");
        var saved =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", "app")
                        .put("revision", "1")
                        .put("contentSha256", "fixed");
        saved.set("definition", definition());
        var compiler = CompilerFixture.create(resources, pins);
        assertThrows(ConfigurationStore.Failure.class, () -> compiler.compile(principal, saved));
        compiler.fixedTeams(true);
        var compiled = compiler.compile(principal, saved);
        var team =
                ConfigurationStore.JSON.readTree(
                        compiled.path("definitionFiles")
                                .path(CompiledTeamDefinition.FILE)
                                .asText());
        assertEquals(2, team.path("members").size());
        var root = team.at("/members/0/definition");
        var child = team.at("/members/1/definition");
        assertNotEquals(root.path("model"), child.path("model"));
        assertTrue(root.path("mcpServers").isEmpty());
        assertEquals("orders", child.at("/mcpServers/0/name").asText());
        var childPin =
                ConfigurationStore.JSON.readTree(
                        Files.readString(
                                pins.resolve(child.path("model").asText().substring(7) + ".json")));
        assertEquals("worker", childPin.path("modelName").asText());
        assertEquals(0.7, childPin.at("/parameters/temperature").asDouble());
        assertTrue(
                compiled.at("/tools/0/configs").findValuesAsText("name").contains("agent_spawn"));
        ((ObjectNode) resources.at("/models/1/configuration")).put("modelName", "rotated");
        assertEquals(compiled, compiler.compile(principal, saved));
        compiler.fixedTeams(false);
        assertThrows(ConfigurationStore.Failure.class, () -> compiler.compile(principal, saved));
        compiler.fixedTeams(true);
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> compiler.compile(new WorkspacePrincipal("t", "other", "u"), saved));
    }

    @Test
    void rejectsNestedCyclesMissingTargetsAndOrderedModesBeforeCompilation() throws Exception {
        var def = definition();
        ((ObjectNode) def.path("members").get(1)).withArray("allowTargets").add("main");
        var cyclic = def;
        assertThrows(
                ConfigurationStore.Failure.class, () -> CompiledTeamDefinition.validate(cyclic));
        def = definition();
        ((ObjectNode) def.path("members").get(0)).withArray("allowTargets").add("missing");
        var missing = def;
        assertThrows(
                ConfigurationStore.Failure.class, () -> CompiledTeamDefinition.validate(missing));
        var ordered = definition();
        ordered.putObject("presentation").put("templateKey", "sequential");
        assertThrows(
                ConfigurationStore.Failure.class, () -> CompiledTeamDefinition.validate(ordered));
    }
}
