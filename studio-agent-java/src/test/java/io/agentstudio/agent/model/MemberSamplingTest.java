package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MemberSamplingTest {
    private static RuntimeModelConfig pin(String protocol, Map<String, Object> extra) {
        return new RuntimeModelConfig("member", "fixture", "", "", protocol,
                Duration.ofSeconds(1), 0d, .7, 256, extra);
    }

    @Test void chatForwardsOnlyExplicitSamplingValuesIncludingZero() {
        for (String protocol : List.of("openai", "openai-chat", "openai-chat-full")) {
            var model = pin(protocol, Map.of("top_k", 0, "studioMaxInputTokens", 8192,
                    "studioKnowledge", true, "model", "override"));
            var body = OpenAiCompatibleClient.requestBody(model, List.of(ChatMessage.user("hello")), List.of(), true);
            assertEquals(0, body.path("top_k").asInt(-1));
            assertEquals(256, body.path("max_tokens").asInt());
            assertEquals("fixture", body.path("model").asText());
            assertFalse(body.has("studioMaxInputTokens") || body.has("studioKnowledge"));
        }
        assertFalse(OpenAiCompatibleClient.requestBody(pin("openai-chat", Map.of()),
                List.of(), List.of(), false).has("top_k"));
    }

    @Test void invalidOrUnsupportedTopKIsRefusedBeforeDispatch() {
        for (Object value : List.of(-1, 1_000_001, 3.5, "12")) {
            assertThrows(IllegalArgumentException.class, () -> OpenAiCompatibleClient.requestBody(
                    pin("openai-chat", Map.of("top_k", value)), List.of(), List.of(), false));
        }
        assertThrows(IllegalArgumentException.class, () -> OpenAiCompatibleClient.requestBody(
                pin("openai-responses", Map.of("top_k", 5)), List.of(), List.of(), true));
    }

    @Test void summaryKeepsOnlySamplingAndInputBudget() {
        var model = pin("anthropic", Map.of("top_k", 12, "studioMaxInputTokens", 4096,
                "studioKnowledge", true, "other", "private"));
        var summary = model.forSummary();
        assertEquals(Map.of("top_k", 12, "studioMaxInputTokens", 4096), summary.extraParameters());
        assertTrue(model.extraParameters().containsKey("studioKnowledge"));
    }
}
