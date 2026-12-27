package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The models are scripted. The three SDKs own the summary trigger, prompt and restored history. */
final class MemberCompactionTest extends GatewayResumeFixture {
    private int leadRequests;

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void nativeMemberCompactionUsesItsOwnModelHonorsHooksAndResumes(RuntimeKind kind) throws Exception {
        requireNativeWorker(kind);
        assumeTrue(mysqlFile == null && redisFile == null);
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> reply(exchange, kind));
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        try (var db = openLocalDatabase()) {
            var spec = configuredTeam(origin, kind);
            RuntimeChatSession chat;
            int count;
            try (var registry = registry(kind, origin)) {
                registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
                chat = registry.createChat("tenant", "space", spec.id(), "A", kind.id(), OWNER);
                var journal = registry.historyStore();
                journal.setCompactionHook(OWNER, false, 0);
                // Cross the configured boundary with the hook paused. Each Harness turn adds two messages.
                int prior = kind == RuntimeKind.AGENTSCOPE ? 12 : 2;
                for (int i = 0; i < prior; i++) turn(registry, chat, "private-user-" + i, "lead-answer");
                assertTrue(requests.stream().noneMatch(MemberCompactionTest::isSummary));
                assertTrue(journal.compactionHook(OWNER).get("records").isEmpty());
                journal.setCompactionHook(OWNER, true, 1);
                turn(registry, chat, "private-user-enabled", "lead-answer");
                var summaries = requests.stream().filter(MemberCompactionTest::isSummary).toList();
                var members = summaries.stream().filter(MemberCompactionTest::isWorker).toList();
                assertFalse(members.isEmpty(), "member did not trigger its native summarizer");
                if (kind == RuntimeKind.PI) assertEquals(members.size(), summaries.size(),
                        "the lead's wider model window must not trigger compaction yet");
                for (var summary : members) {
                    String prompt = summary.path("messages").toString();
                    assertTrue(prompt.contains("member-task") || prompt.contains("member-answer"));
                    assertFalse(prompt.contains("private-user-") || prompt.contains("Lead instructions"));
                    assertFalse(prompt.contains("Worker instructions") || prompt.contains(TOOL));
                    assertFalse(summary.has("tool_choice"));
                }
                var records = journal.compactionHook(OWNER).get("records");
                count = records.size();
                assertEquals(summaries.size(), count);
                for (var record : records) {
                    assertEquals("succeeded", record.path("status").asText());
                    assertEquals(kind.id(), record.path("runtime").asText());
                    assertEquals(chat.sessionId(), record.path("sessionId").asText());
                }
                assertMemberAudit(registry.eventStore().sessionTranscript(chat.sessionId(), 0), members.size());
                journal.setCompactionHook(OWNER, false, 2);
            }
            requests.clear();
            try (var registry = registry(kind, origin)) {
                turn(registry, resolve(registry, chat, spec), "private-user-after-restart", "lead-answer");
                assertTrue(requests.stream().noneMatch(MemberCompactionTest::isSummary));
                assertEquals(count, registry.historyStore().compactionHook(OWNER).get("records").size());
                var resumed = requests.stream().filter(MemberCompactionTest::isWorker).findFirst().orElseThrow();
                String messages = resumed.path("messages").toString();
                assertTrue(messages.contains("member-brief"));
                assertFalse(messages.contains("lead-brief") || messages.contains("private-user-"));
                assertTrue(requests.stream().filter(r -> !isWorker(r))
                        .noneMatch(r -> r.path("messages").toString().contains("member-brief")));
            }
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    private static void assertMemberAudit(List<RuntimeEvent> events, int expected) {
        var evidence = events.stream().filter(e -> "worker".equals(e.source())
                && "context_compaction".equals(e.payload().path("purpose").asText())).toList();
        assertEquals(expected * 2, evidence.size());
        for (int i = 0; i < evidence.size(); i += 2) {
            var start = evidence.get(i);
            var end = evidence.get(i + 1);
            assertEquals("span.model_request_start", start.type());
            assertEquals("span.model_request_end", end.type());
            assertEquals("succeeded", end.payload().path("status").asText());
            assertEquals(1, end.payload().path("model_attempts").asInt());
            assertTrue(end.payload().path("model_elapsed_ms").asLong(-1) >= 0);
            assertEquals(start.runId(), end.runId());
            assertEquals(start.payload().get("request_id"), end.payload().get("request_id"));
            for (var event : List.of(start, end)) {
                var body = event.payload();
                assertEquals("worker", body.path("member_key").asText());
                assertFalse(body.path("member_instance_id").asText().isBlank());
                assertEquals(body.get("member_instance_id"), body.get("parent_span_id"));
                assertFalse(body.toString().contains("member-task") || body.toString().contains("member-brief"));
            }
        }
    }

    @Override String pin(String origin, String model) throws Exception {
        if (!"worker-model".equals(model)) return super.pin(origin, model);
        var config = JSON.createObjectNode().put("modelName", model).put("baseUrl", origin + "/v1")
                .put("credentialRef", "FIXTURE").put("contextWindow", 8192);
        return broker.register(JSON.writeValueAsBytes(config));
    }

    private RuntimeAgentSpec configuredTeam(String origin, RuntimeKind kind) throws Exception {
        ObjectNode lead = team(origin, true).rawDefinition().deepCopy();
        var files = (ObjectNode) lead.get("definitionFiles");
        var policy = (ObjectNode) JSON.readTree(files.get(TeamBinding.FILE).asText());
        files.put(TeamBinding.FILE, policy.put("mode", "react").toString());
        // Only the application carries compression settings. No member gets the root's grants or prompt.
        switch (kind) {
            case AGENTSCOPE -> files.put("studio/harnessCompaction.json", "{\"triggerMessages\":23}");
            case GOOGLE_ADK -> files.put("studio/adkCompaction.json", "{\"compactionInterval\":1,\"overlapSize\":0}");
            // 536 tokens available to the member. The default 65,536-token lead has plenty of space.
            case PI -> files.put("studio/piCompaction.json", "{\"reserveTokens\":7656,\"keepRecentTokens\":80}");
        }
        return MultiRuntimeHttpServer.pinnedSpec("tenant", "space", "agent", "notes", "Notes",
                lead, new LinkedHashMap<>());
    }

    private static boolean isWorker(JsonNode input) {
        return "worker-model".equals(input.path("model").asText());
    }

    private static boolean isSummary(JsonNode input) {
        return input.path("tools").isEmpty();
    }

    private void reply(HttpExchange exchange, RuntimeKind kind) throws IOException {
        try (exchange) {
            var input = JSON.readTree(exchange.getRequestBody());
            requests.add(input);
            var body = JSON.createObjectNode();
            var choice = body.putArray("choices").addObject().put("finish_reason", "stop");
            var message = choice.putObject("message").put("role", "assistant");
            if (isSummary(input)) {
                message.put("content", isWorker(input) ? "member-brief" : "lead-brief");
            } else if (isWorker(input)) {
                message.put("content", "member-answer");
            } else if (++leadRequests % 2 == 0) {
                message.put("content", "lead-answer");
            } else {
                String tool = switch (kind) {
                    case AGENTSCOPE -> "agent_spawn";
                    case PI -> "subagent";
                    case GOOGLE_ADK -> "member_0";
                };
                // Give Harness a safe cut beyond its recent-token budget, and Pi enough history to trigger.
                String task = "member-task-" + leadRequests + switch (kind) {
                    case AGENTSCOPE -> leadRequests <= 5 ? "abc".repeat(720) : "";
                    case PI -> "abc".repeat(520);
                    case GOOGLE_ADK -> "";
                };
                var args = JSON.createObjectNode();
                if (kind == RuntimeKind.GOOGLE_ADK) args.put("request", task);
                else args.put("agent_id", "worker").put("task", task);
                choice.put("finish_reason", "tool_calls");
                message.putArray("tool_calls").addObject().put("id", "call-" + leadRequests).put("type", "function")
                        .putObject("function").put("name", tool).put("arguments", args.toString());
            }
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
