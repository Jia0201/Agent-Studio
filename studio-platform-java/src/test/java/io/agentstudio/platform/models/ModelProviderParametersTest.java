package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ModelProviderParametersTest {
    private static ObjectNode snapshot(String adapter, String dialect) {
        var snapshot = JSON.createObjectNode().put("model", "sample");
        var endpoint = snapshot.putObject("endpoint").put("adapter", adapter);
        if (dialect != null) endpoint.put("parameterDialect", dialect);
        snapshot.putArray("messages").addObject().put("role", "user").put("content", "test");
        snapshot.putObject("parameters");
        return snapshot;
    }

    @ParameterizedTest
    @ValueSource(strings = {"enabled", "disabled"})
    void deepSeekUsesNestedThinkingAndLeavesReasoningEffortFlat(String mode) {
        var snapshot = snapshot("openai", "deepseek");
        snapshot.withObject("parameters").put("thinking_mode", mode).put("reasoning_effort", "high");
        var request = ModelProvider.request(snapshot);
        assertEquals(mode, request.at("/thinking/type").textValue());
        assertFalse(request.has("thinking_mode"));
        assertFalse(request.has("enable_thinking"));
        assertEquals("high", request.path("reasoning_effort").textValue());
        assertEquals(mode, snapshot.at("/parameters/thinking_mode").textValue());
    }

    @ParameterizedTest
    @CsvSource({"enabled,true", "disabled,false"})
    void qwenSendsABooleanAndPreservesExplicitZeroes(String mode, boolean enabled) {
        var snapshot = snapshot("openai", "qwen");
        snapshot.withObject("parameters").put("thinking_mode", mode)
                .put("temperature", 0).put("top_p", 0).put("top_k", 0);
        var request = ModelProvider.request(snapshot);
        assertTrue(request.path("enable_thinking").isBoolean());
        assertEquals(enabled, request.path("enable_thinking").booleanValue());
        assertFalse(request.has("thinking_mode"));
        assertFalse(request.has("thinking"));
        for (var key : new String[] {"temperature", "top_p", "top_k"})
            assertEquals(0, request.path(key).asInt(-1));
    }

    @Test
    void responsesUsesNestedEffortAndKeepsInputAndTokenMapping() {
        var snapshot = snapshot("openai-responses", "standard");
        snapshot.withObject("parameters").put("reasoning_effort", "medium").put("max_tokens", 250);
        var request = ModelProvider.request(snapshot);
        assertEquals("medium", request.at("/reasoning/effort").textValue());
        assertEquals(250, request.path("max_output_tokens").asInt());
        assertEquals(snapshot.get("messages"), request.get("input"));
        assertFalse(request.has("messages"));
        assertFalse(request.has("max_tokens"));
        assertFalse(request.has("reasoning_effort"));
    }

    @ParameterizedTest
    @CsvSource({"openai,deepseek", "openai,qwen", "openai-responses,standard", "anthropic,anthropic"})
    void omittedSettingsStayAbsent(String adapter, String dialect) {
        var request = ModelProvider.request(snapshot(adapter, dialect));
        for (var key : new String[] {"thinking", "thinking_mode", "enable_thinking", "reasoning",
                "reasoning_effort", "temperature", "top_p", "top_k"})
            assertFalse(request.has(key), key);
        if (adapter.equals("anthropic")) assertEquals(4096, request.path("max_tokens").asInt());
        else assertFalse(request.has("max_tokens"));
        assertFalse(request.has("max_output_tokens"));
    }

    @ParameterizedTest
    @CsvSource({"openai,", "openai,standard", "openai,kimi", "openai,mimo", "anthropic,qwen",
            "anthropic,deepseek"})
    void unrelatedAdaptersOrDialectsKeepOriginalFields(String adapter, String dialect) {
        var snapshot = snapshot(adapter, dialect);
        snapshot.withObject("parameters").put("thinking_mode", "disabled").put("reasoning_effort", "low");
        var request = ModelProvider.request(snapshot);
        assertEquals("disabled", request.path("thinking_mode").textValue());
        assertEquals("low", request.path("reasoning_effort").textValue());
        assertFalse(request.has("thinking"));
        assertFalse(request.has("enable_thinking"));
        assertFalse(request.has("reasoning"));
    }
}
