package io.agentstudio.agent.runtime.adk;

import io.agentstudio.agent.model.PinBrokerFixture;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.SkillCatalogSupport;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

class GoogleAdkRuntimeEngineTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final PinBrokerFixture broker = new PinBrokerFixture();
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void runsRealGoogleAdkLlmAgentWithBaseLlmAndSkillBaseTool()
            throws Exception {
        String modelId = pinnedModel();
        PinnedModelResolver resolver =
                new PinnedModelResolver(
                        Set.of("http://127.0.0.1:18107/v1"),
                        broker.environment(java.util.Map.of("STUDIO_MODEL_APPROVED_ADK_TEST_KEY_ENDPOINT", "http://127.0.0.1:18107/v1",
                                "STUDIO_MODEL_UPSTREAM_ADK_TEST_KEY", "sk-test-adk-key")::get));

        AtomicInteger step = new AtomicInteger(0);
        StudioPinnedBaseLlm.ModelInvoker stubInvoker =
                (model, messages, tools, stream, cancelled, listener) -> {
                    int call = step.incrementAndGet();
                    assertTrue(
                            tools.stream()
                                    .anyMatch(
                                            t ->
                                                    t.name()
                                                            .equals(
                                                                    SkillCatalogSupport
                                                                            .LOAD_SKILL_TOOL_NAME)));
                    if (call == 1) {
                        return new OpenAiCompatibleClient.CompletionResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiCompatibleClient.ToolCall(
                                                "adk_call_1",
                                                SkillCatalogSupport.LOAD_SKILL_TOOL_NAME,
                                                "{\"skill_name\":\"shipping\",\"path\":\"SKILL.md\"}")),
                                "tool_calls");
                    }
                    assertTrue(
                            messages.stream()
                                    .anyMatch(
                                            m ->
                                                    "tool".equals(m.role())
                                                            && m.content()
                                                                    .contains("Express 24h")));
                    listener.onTextDelta("Express shipping ");
                    listener.onTextDelta("delivers in 24h.");
                    return new OpenAiCompatibleClient.CompletionResult(
                            "Express shipping delivers in 24h.", "", List.of(), "stop");
                };

        try (GoogleAdkRuntimeEngine engine =
                new GoogleAdkRuntimeEngine(resolver, stubInvoker, new StudioMcpToolClient())) {
            RuntimeAgentSpec spec =
                    new RuntimeAgentSpec(
                            "agent-adk-1",
                            "default",
                            "ns-adk",
                            "key-adk-1",
                            "ADK Shipping Assistant",
                            modelId,
                            "Answer shipping inquiries using published skills.",
                            6,
                            "",
                            List.of(new RuntimeAgentSpec.SkillSpec("sk-1", "shipping", "1")),
                            List.of(),
                            Map.of("skills/shipping/SKILL.md", "Express 24h shipping available."),
                            JSON.createObjectNode().put("model", modelId));
            engine.registerAgent("default", "ns-adk", spec);
            RuntimeChatSession session =
                    engine.createChat("default", "ns-adk", spec, "Shipping chat");
            assertEquals(RuntimeKind.GOOGLE_ADK, session.runtimeKind());
            assertEquals("google-adk-java-1.16.0", session.engineId());

            InMemoryEventStore sink = new InMemoryEventStore();
            JsonNode receipt = engine.submitTurn(session, spec, "How fast is shipping?", sink);
            assertTrue(receipt.path("accepted").asBoolean());
            assertEquals("google-adk", receipt.path("runtime").asText());

            List<RuntimeEvent> events = waitForTerminalEvent(sink, session.sessionId());
            assertTrue(events.stream().anyMatch(e -> e.type().equals("session.run_started")));
            assertTrue(events.stream().anyMatch(e -> e.type().equals("tool.call")));
            assertTrue(events.stream().anyMatch(e -> e.type().equals("tool.result")));
            assertTrue(events.stream().anyMatch(e -> e.type().equals("agent.output.delta")));
            assertTrue(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e.type().equals("agent.message")
                                                    && e.payload()
                                                            .path("text")
                                                            .asText()
                                                            .contains("24h")));
            assertTrue(events.stream().anyMatch(e -> e.type().equals("session.run_finished")));
            assertEquals(2, step.get());
        }
    }

    private static List<RuntimeEvent> waitForTerminalEvent(
            InMemoryEventStore sink, String sessionId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            List<RuntimeEvent> events = sink.list(sessionId, 0, 200);
            if (events.stream()
                    .anyMatch(
                            e ->
                                    e.type().equals("session.run_finished")
                                            || e.type().equals("session.run_failed")
                                            || e.type().equals("session.run_cancelled"))) {
                return events;
            }
            Thread.sleep(25);
        }
        fail("Timed out waiting for terminal Google ADK runtime event");
        return List.of();
    }

    private String pinnedModel() throws Exception {
        byte[] bytes =
                JSON.writeValueAsBytes(
                        Map.of(
                                "modelName",
                                "gemini-compatible-test",
                                "baseUrl",
                                "http://127.0.0.1:18107/v1",
                                "credentialRef",
                                "ADK_TEST_KEY",
                                "requestTimeoutMs",
                                30000,
                                "parameters",
                                Map.of("temperature", 0.1)));
        return broker.register(bytes);
    }
}
