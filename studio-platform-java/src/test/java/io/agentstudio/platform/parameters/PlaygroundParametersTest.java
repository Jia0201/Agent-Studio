package io.agentstudio.platform.parameters;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PlaygroundParametersTest {
    private static ObjectNode oldDeployment(String id, String adapter, String dialect) {
        var model = JSON.createObjectNode().put("catalogModelId", id)
                .put("publicModelVersionId", "fixture").put("catalogRevision", "fixture");
        model.putObject("parameterContracts");
        var config = model.putObject("config").put("model", id);
        config.set("capabilities", node(Map.of("operations", List.of("chat"), "parameters", List.of())));
        config.putObject("endpointConfig").putObject("chat")
                .put("adapter", adapter).put("parameterDialect", dialect);
        return model;
    }

    private static JsonNode definition(ArrayNode definitions, String key) {
        for (var d : definitions) if (d.path("key").asText().equals(key)) return d;
        throw new AssertionError(key);
    }

    private static ObjectNode custom(Object value) {
        return JSON.createObjectNode().put("mode", "custom").set("value", node(value));
    }

    @Test
    void qwenTrialUsesTheSameRulesForLegacyAndNewDeploymentsWithoutSendingHints() {
        String id = "qwen3.6-flash-2026-04-16";
        var model = oldDeployment(id, "openai", "qwen");
        var defs = PlaygroundParameters.definitions(model, "chat");
        model.set("parameterContracts", CatalogChatParameters.contracts("qwen", id));
        assertEquals(defs, PlaygroundParameters.definitions(model, "chat"));
        assertEquals(20, definition(defs, "top_k").path("providerDefaultValue").asInt());
        assertEquals(0.6, definition(defs, "temperature").at("/providerDefaultsByThinkingMode/enabled").asDouble());
        assertEquals(0.8, definition(defs, "top_p").at("/providerDefaultsByThinkingMode/disabled").asDouble());
        assertTrue(ModelParameters.resolve(defs, JSON.createObjectNode()).parameters().isEmpty());
        var trial = node(Map.of("temperature", custom(0), "top_p", custom(.77), "top_k", custom(25)));
        var result = ModelParameters.resolve(defs, trial);
        assertEquals(node(Map.of("temperature", 0, "top_p", .77, "top_k", 25)), result.parameters());
        for (var invalid : List.of(Map.of("temperature", custom(2)), Map.of("top_p", custom(0)),
                Map.of("top_k", custom(1.5)), Map.of("top_k", custom(101))))
            assertThrows(Failure.class, () -> ModelParameters.resolve(defs, node(invalid)));
        assertFalse(model.toString().contains("providerDefaultValue"));
    }

    @Test
    void deepSeekRespectsImplicitAndExplicitThinkingModes() {
        var flash = PlaygroundParameters.definitions(oldDeployment("deepseek-flash", "openai", "deepseek"), "chat");
        assertTrue(ModelParameters.resolve(flash, JSON.createObjectNode()).parameters().isEmpty());
        assertFalse(flash.findValuesAsText("key").contains("top_k"));
        var temperature = node(Map.of("temperature", custom(0)));
        assertEquals("PARAMETER_DISABLED",
                assertThrows(Failure.class, () -> ModelParameters.resolve(flash, temperature)).getMessage());
        var off = node(Map.of("thinking_mode", custom("disabled"), "temperature", custom(0)));
        assertEquals(0, ModelParameters.resolve(flash, off).parameters().path("temperature").asInt(-1));
        assertThrows(Failure.class, () -> ModelParameters.resolve(flash, node(Map.of("top_p", custom(.9)))));
        var p = node(Map.of("top_p", custom(.97)));
        assertEquals(.97, ModelParameters.resolve(flash, p).parameters().path("top_p").asDouble());
        var pro = PlaygroundParameters.definitions(oldDeployment("deepseek-v4-pro", "openai", "deepseek"), "chat");
        assertThrows(Failure.class, () -> ModelParameters.resolve(pro, p));
        var noThinking = node(Map.of("thinking_mode", custom("disabled"), "top_p", custom(.7)));
        assertEquals(.7, ModelParameters.resolve(pro, noThinking).parameters().path("top_p").asDouble());
    }

    @Test
    void selectableFieldsFollowModelFamilyAndAdapter() {
        var gpt = PlaygroundParameters.definitions(oldDeployment("gpt-6.2-sol", "openai-responses", "standard"), "chat");
        assertEquals(List.of("system", "max_tokens", "reasoning_effort"), gpt.findValuesAsText("key"));
        assertThrows(Failure.class, () -> ModelParameters.resolve(gpt, node(Map.of("temperature", custom(0)))));
        var older = PlaygroundParameters.definitions(oldDeployment("gpt-4.1", "openai-responses", "standard"), "chat");
        assertEquals(List.of("system", "temperature", "top_p", "max_tokens"), older.findValuesAsText("key"));
        assertEquals(1, definition(older, "temperature").path("providerDefaultValue").asInt());
        var base = PlaygroundParameters.definitions(oldDeployment("gpt-5.4", "openai-responses", "standard"), "chat");
        assertTrue(base.findValuesAsText("key").containsAll(List.of("temperature", "top_p")));
        assertFalse(base.findValuesAsText("key").contains("reasoning_effort"));
        var pro = PlaygroundParameters.definitions(oldDeployment("gpt-5.4-pro", "openai-responses", "standard"), "chat");
        assertFalse(pro.findValuesAsText("key").contains("temperature"));
        for (var provider : Map.of("anthropic", "claude-opus-4-7", "glm", "glm-5.3", "doubao", "doubao-seed-2-0-lite",
                "google", "gemini-3.1-pro", "xiaomi", "mimo-v2", "kimi", "kimi-k3.1-pro", "minimax", "MiniMax-M4").entrySet()) {
            var defs = (ArrayNode) CatalogChatParameters.contracts(provider.getKey(), provider.getValue())
                    .at("/chat/definitions");
            assertTrue(defs.findValuesAsText("key").containsAll(List.of("system", "max_tokens")));
            assertFalse(defs.findValuesAsText("key").contains("top_k"));
            assertTrue(ModelParameters.resolve(defs, JSON.createObjectNode()).parameters().isEmpty());
        }
    }
}
