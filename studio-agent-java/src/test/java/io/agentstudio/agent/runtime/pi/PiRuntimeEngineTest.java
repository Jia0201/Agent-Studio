package io.agentstudio.agent.runtime.pi;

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
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

class PiRuntimeEngineTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final PinBrokerFixture broker = new PinBrokerFixture();
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void sessionTreeSupportsBranchingAndJsonlPersistence(@TempDir Path tempDir) throws Exception {
        PiSessionTree tree = new PiSessionTree("sess-branch-1", tempDir);
        var u1 = tree.append("user", "Hello", null, null, List.of());
        var a1 = tree.append("assistant", "Hi there", null, null, List.of());
        tree.append("user", "Branch A", null, null, List.of());
        assertEquals(3, tree.activeBranchMessages().size());

        tree.branchTo(a1.id());
        tree.append("user", "Branch B", null, null, List.of());
        var branchBMessages = tree.activeBranchMessages();
        assertEquals(3, branchBMessages.size());
        assertEquals("Branch B", branchBMessages.get(2).content());
        assertEquals(u1.id(), tree.activeBranchMessages().get(0).content().equals("Hello") ? u1.id() : "");

        Path jsonl = tempDir.resolve("sess-branch-1.jsonl");
        assertTrue(Files.isRegularFile(jsonl));
        assertEquals(4, Files.readAllLines(jsonl).size());
    }

    @Test
    void executesMultiTurnLoopWithSkillLoadingHooksAndStreaming(@TempDir Path tempDir)
            throws Exception {
        String modelId = pinnedModel();
        PinnedModelResolver resolver =
                new PinnedModelResolver(
                        Set.of("http://127.0.0.1:18107/v1"),
                        broker.environment(java.util.Map.of("STUDIO_MODEL_APPROVED_TEST_KEY_ENDPOINT", "http://127.0.0.1:18107/v1",
                                "STUDIO_MODEL_UPSTREAM_TEST_KEY", "sk-test-pi-key")::get));

        AtomicInteger calls = new AtomicInteger(0);
        PiAgentLoop.ModelInvoker stubInvoker =
                (model, messages, tools, cancelled, listener) -> {
                    int n = calls.incrementAndGet();
                    if (n == 1) {
                        listener.onReasoningDelta("Need to inspect refund policy skill.");
                        return new OpenAiCompatibleClient.CompletionResult(
                                "",
                                "Need to inspect refund policy skill.",
                                List.of(
                                        new OpenAiCompatibleClient.ToolCall(
                                                "tc_1",
                                                SkillCatalogSupport.LOAD_SKILL_TOOL_NAME,
                                                "{\"skill_name\":\"refund\",\"path\":\"SKILL.md\"}")),
                                "tool_calls");
                    }
                    assertTrue(
                            messages.stream()
                                    .anyMatch(
                                            m ->
                                                    "tool".equals(m.role())
                                                            && m.content().contains("30-day refund")));
                    listener.onTextDelta("Refunds are ");
                    listener.onTextDelta("allowed within 30 days.");
                    return new OpenAiCompatibleClient.CompletionResult(
                            "Refunds are allowed within 30 days.", "", List.of(), "stop");
                };

        AtomicInteger hookCount = new AtomicInteger(0);
        PiToolHook auditHook =
                new PiToolHook() {
                    @Override
                    public void afterToolCall(
                            String runId,
                            String toolName,
                            JsonNode arguments,
                            String result,
                            boolean error) {
                        hookCount.incrementAndGet();
                    }
                };

        try (PiRuntimeEngine engine =
                new PiRuntimeEngine(
                        resolver,
                        stubInvoker,
                        new StudioMcpToolClient(),
                        List.of(auditHook),
                        tempDir.resolve("sessions"))) {
            RuntimeAgentSpec spec =
                    new RuntimeAgentSpec(
                            "agent-pi-1",
                            "default",
                            "ns-1",
                            "key-1",
                            "Pi Support Agent",
                            modelId,
                            "You are a concise support agent.",
                            4,
                            "",
                            List.of(new RuntimeAgentSpec.SkillSpec("s1", "refund", "1")),
                            List.of(),
                            Map.of("skills/refund/SKILL.md", "30-day refund policy applies."),
                            JSON.createObjectNode().put("model", modelId));
            engine.registerAgent("default", "ns-1", spec);
            RuntimeChatSession session = engine.createChat("default", "ns-1", spec, "Refund chat");
            assertEquals(RuntimeKind.PI, session.runtimeKind());

            InMemoryEventStore sink = new InMemoryEventStore();
            JsonNode receipt = engine.submitTurn(session, spec, "What is the refund policy?", sink);
            assertTrue(receipt.path("accepted").asBoolean());
            assertEquals("pi", receipt.path("runtime").asText());

            List<RuntimeEvent> events = waitForTerminalEvent(sink, session.sessionId());
            assertTrue(events.stream().anyMatch(e -> e.type().equals("session.run_started")));
            assertTrue(events.stream().anyMatch(e -> e.type().equals("agent.thinking")));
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
                                                            .contains("30 days")));
            assertTrue(events.stream().anyMatch(e -> e.type().equals("session.run_finished")));
            assertEquals(1, hookCount.get());
            assertEquals(2, calls.get());
        }
    }

    private static List<RuntimeEvent> waitForTerminalEvent(
            InMemoryEventStore sink, String sessionId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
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
            Thread.sleep(20);
        }
        fail("Timed out waiting for terminal Pi runtime event");
        return List.of();
    }

    String pinnedModel() throws Exception {
        byte[] bytes =
                JSON.writeValueAsBytes(
                        Map.of(
                                "modelName",
                                "test-chat-model",
                                "baseUrl",
                                "http://127.0.0.1:18107/v1",
                                "credentialRef",
                                "TEST_KEY",
                                "requestTimeoutMs",
                                30000,
                                "parameters",
                                Map.of("temperature", 0.2)));
        return broker.register(bytes);
    }
}
