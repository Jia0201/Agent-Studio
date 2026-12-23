package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CatalogVisionTest {
    private ObjectNode config(String id, String operation, String adapter) {
        var config = JSON.createObjectNode().put("model", id);
        config.putObject("capabilities").put("vision", false).putArray("operations").add(operation);
        config.putObject("endpointConfig").putObject(operation).put("adapter", adapter);
        return config;
    }

    @ParameterizedTest
    @CsvSource({
        "openai,gpt-6.3-astra,true", "openai,gpt-4o-mini-2024-07-18,true",
        "openai,gpt-image-2.6-sunburst,false", "openai,gpt-4o-transcribe,false",
        "openai,gpt-3.5-turbo,false", "openai,gpt-next,false", "openai,o3-mini,false",
        "deepseek,deepseek-flash,true", "deepseek,deepseek-v4-pro,false",
        "qwen,qwen3-vl-plus,true", "qwen,qwen3.5-397b-a17b,true", "qwen,qwen3.7-plus,true",
        "qwen,qwen3.5-omni-flash,false", "qwen,qwen3-32b,false", "qwen,qwen-image-3.0,false",
        "anthropic,claude-sonnet-5,true", "anthropic,claude-3-5-sonnet-20241022,true",
        "google,gemini-3.8-flash,true", "google,gemini-2.5-flash-preview-tts,false",
        "glm,glm-4.6v,true", "glm,glm-5.3-flashx,true", "glm,glm-5.2,false",
        "kimi,kimi-k3.1-pro,true", "kimi,kimi-k2.5,true", "kimi,kimi-k2,false",
        "xiaomi,mimo-v2.6-pro,true", "xiaomi,mimo-v2.5-pro,false",
        "minimax,MiniMax-M4,true", "minimax,MiniMax-M2.7,false",
        "doubao,doubao-seed-2-0-lite-260428,true", "doubao,doubao-embedding,false"
    })
    void classifyChatInput(String provider, String id, boolean vision) {
        String adapter = switch (provider) {
            case "openai" -> "openai-responses";
            case "anthropic" -> "anthropic";
            default -> "openai";
        };
        assertEquals(vision, CatalogVision.supports(provider, config(id, "chat", adapter)));
    }

    @Test
    void onlyVideoWithImageInputGetsAFrame() {
        assertTrue(CatalogVision.supports("qwen", config("wan2.6-i2v", "video", "dashscope-video")));
        assertFalse(CatalogVision.supports("qwen", config("wan2.7-t2v", "video", "dashscope-video")));
        assertFalse(CatalogVision.supports("qwen", config("wan2.7-i2v", "video", "openai")));
    }

    @Test
    void neverInferFromCustomNamesOrMutateStoredCapabilities() {
        String id = "gpt-6.3-astra";
        var provider = JSON.createObjectNode().put("catalogProviderId", "openai");
        var deployment = JSON.createObjectNode();
        var config = config(id, "chat", "openai-responses");
        deployment.set("config", config);
        assertFalse(CatalogVision.capabilities(deployment, provider).path("vision").asBoolean());
        deployment.put("publicModelVersionId", "1").put("catalogRevision", "1").put("catalogModelId", id);
        assertTrue(CatalogVision.capabilities(deployment, provider).path("vision").asBoolean());
        assertFalse(config.at("/capabilities/vision").asBoolean());
        assertFalse(CatalogVision.capabilities(deployment, null).path("vision").asBoolean());
        config.put("model", "different");
        assertFalse(CatalogVision.capabilities(deployment, provider).path("vision").asBoolean());
    }
}
