package io.agentstudio.platform.compilation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

class A2uiCompilationTest {
    @TempDir Path output;

    private ObjectNode catalog() {
        var catalog = JSON.createObjectNode();
        catalog.put("environmentId", "env-1");
        catalog.putArray("vaultIds");
        catalog.putArray("models")
                .addObject()
                .put("tenantId", "t")
                .put("workspaceId", "w")
                .put("userId", "u")
                .put("id", "demo")
                .put("revision", "1")
                .putObject("configuration")
                .put("modelName", "demo-chat")
                .put("credentialRef", "MODEL_KEY")
                .put("baseUrl", "https://example.org/v1");
        return catalog;
    }

    private ObjectNode saved(boolean a2uiEnabled) throws Exception {
        var definition = (ObjectNode) JSON.readTree(ConfigurationApiTest.DEFINITION);
        var member = (ObjectNode) definition.at("/members/0");
        member.put("systemPrompt", "你是订单查询助手");
        member.putObject("model").put("id", "demo").put("revision", "1");
        var memberKey = member.path("key").asText();
        var presentation =
                definition.has("presentation")
                        ? (ObjectNode) definition.get("presentation")
                        : definition.putObject("presentation");
        var membersUi =
                presentation.has("members")
                        ? (ObjectNode) presentation.get("members")
                        : presentation.putObject("members");
        var memberUi =
                membersUi.has(memberKey)
                        ? (ObjectNode) membersUi.get(memberKey)
                        : membersUi.putObject(memberKey).put("role", "assistant");
        memberUi.put("a2uiEnabled", a2uiEnabled);
        var saved = JSON.createObjectNode();
        saved.put("id", "app-" + a2uiEnabled)
                .put("revision", "1")
                .put("contentSha256", ConfigurationStore.hash(JSON.writeValueAsString(definition)))
                .set("definition", definition);
        return saved;
    }

    @Test
    void a2uiDisabledLeavesSystemPromptUntouchedForPlainTextDescription() throws Exception {
        var compiler = CompilerFixture.create(catalog(), output.resolve("off"));
        var compiled = compiler.compile(new WorkspacePrincipal("t", "w", "u"), saved(false));
        assertEquals("你是订单查询助手", compiled.path("system").asText());
    }

    @Test
    void a2uiEnabledAppendsOfficialV1DynamicCardCatalogInstructions() throws Exception {
        var compiler = CompilerFixture.create(catalog(), output.resolve("on"));
        var compiled = compiler.compile(new WorkspacePrincipal("t", "w", "u"), saved(true));
        String system = compiled.path("system").asText();
        assertTrue(system.startsWith("你是订单查询助手\n\n"));
        assertTrue(system.contains("https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json"));
        assertTrue(system.contains("createSurface"));
        assertTrue(system.contains("updateComponents"));
        assertTrue(system.contains("updateDataModel"));
    }
}
