package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MemberInputBudgetTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void separateBudgetCountsHistoryTextToolsAndNoBinaryData() throws Exception {
        var body = JSON.createObjectNode();
        var messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", "hello");
        var parts = messages.addObject().put("role", "user").putArray("content");
        parts.addObject().put("type", "text").put("text", "world");
        parts.addObject().put("type", "image_url").put("image_url", "binary".repeat(200));
        MemberInputBudget.check(body, 4);
        assertThrows(ModelFailure.class, () -> MemberInputBudget.check(body, 3));
        body.putArray("tools").addObject().put("name", "lookup");
        assertThrows(ModelFailure.class, () -> MemberInputBudget.check(body, 4));
        MemberInputBudget.check(body, null);
        MemberInputBudget.check(body, 100);
    }

    @Test void onlyTheTrustedTopLevelPinSetsTheInputLimit() {
        var config = JSON.createObjectNode();
        config.putObject("parameters").put("max_tokens", 120).put("studioMaxInputTokens", 32);
        assertNull(PinnedModelResolver.inputLimit(config));
        assertEquals(48, PinnedModelResolver.inputLimit(config.put("maxInputTokens", 48)));
        assertThrows(IllegalArgumentException.class, () -> PinnedModelResolver.inputLimit(config.put("maxInputTokens", 0)));
        assertThrows(IllegalArgumentException.class, () -> PinnedModelResolver.inputLimit(config.put("maxInputTokens", 4.2)));
    }

    @Test void nativeTransportStopsBeforeDispatch() {
        var transport = new KnowledgeTransport(null, null, null, 1);
        var request = HttpRequest.builder().url("http://localhost").method("POST")
                .body("""
                        {"messages":[{"role":"user","content":"too much"}]}
                        """).build();
        var failure = assertThrows(IllegalStateException.class, () -> transport.execute(request));
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_INPUT_TOKEN_LIMIT", failure.getMessage());
    }

    @Test void sharedModelProxyGivesTheSameFailureWithZeroAttempts() {
        String url = "http://127.0.0.1:1/v1/chat/completions";
        var model = new RuntimeModelConfig("model", "model", url, "fixture", "openai-chat-full",
                Duration.ofSeconds(5), null, null, 64, Map.of("studioMaxInputTokens", 1));
        var call = new SessionCall();
        var timing = SessionModelProxy.observe(call, Long.MAX_VALUE);
        var failure = assertThrows(ModelFailure.class, () -> SessionModelProxy.complete(
                model, Set.of(url), List.of(ChatMessage.user("too much")), List.of(), call, null));
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_INPUT_TOKEN_LIMIT", failure.code());
        var event = JSON.createObjectNode();
        timing.writeTo(event);
        assertEquals(0, event.path("model_attempts").asInt(-1));
    }
}
