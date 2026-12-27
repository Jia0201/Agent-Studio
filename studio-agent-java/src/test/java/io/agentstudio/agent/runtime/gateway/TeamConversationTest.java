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
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Real pinned SDKs and journal, with only the model replies scripted over loopback. */
final class TeamConversationTest extends GatewayResumeFixture {
    private static final Pattern AGENT_KEY = Pattern.compile("agent_key: (agent:worker:[a-f0-9]+)");
    private final Queue<ObjectNode> replies = new ConcurrentLinkedQueue<>();
    private HttpServer stub;
    private String origin;
    private final CountDownLatch slowRequest = new CountDownLatch(1);
    private final CountDownLatch releaseModel = new CountDownLatch(1);
    private volatile boolean stall;

    @AfterEach
    void closeModel() {
        releaseModel.countDown();
        if (stub != null) stub.stop(0);
        Arrays.fill(key, (byte) 0);
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void memberResumesAfterRestartAndOnRepeatedDelegation(RuntimeKind kind) throws Exception {
        var spec = setup(kind, false);
        try (var db = openLocalDatabase()) {
            RuntimeChatSession chat;
            try (var registry = registry(kind, origin)) {
                chat = register(registry, spec, kind);
                delegate(kind, "inspect-doc-47");
                call(TOOL, Map.of("skill_name", "guide"));
                answer("member-note-47");
                answer("summary-one");
                turn(registry, chat, "private-question-one", "summary-one");
                assertTrue(messages(2).contains(GUIDE));
                assertFalse(messages(3).contains(GUIDE));
                assertFalse(offered(1, "sendMessage"));
                assertNoDelegation(1);
            }
            try (var registry = registry(kind, origin)) {
                var resumed = resolve(registry, chat, spec);
                String handle = null;
                if (kind == RuntimeKind.AGENTSCOPE) {
                    handle = handleFrom(3);
                    call("agent_send", Map.of("agent_key", handle, "message", "continue-analysis"));
                } else {
                    delegate(kind, "continue-analysis");
                }
                answer("member-note-two");
                answer("summary-two");
                turn(registry, resumed, "private-question-two", "summary-two");
                if (kind == RuntimeKind.AGENTSCOPE) assertTrue(offered(4, "agent_send"));
                assertTrue(messages(5).contains("inspect-doc-47"));
                assertTrue(messages(5).contains("member-note-47"));
                assertTrue(messages(5).contains("continue-analysis"));
                assertTrue(messages(5).contains(GUIDE), "restore the member's own tool result without replay");
                assertFalse(messages(5).contains("private-question-"));
                assertFalse(messages(6).contains(GUIDE));
                delegate(kind, "final-check");
                answer("member-note-three");
                answer("summary-three");
                turn(registry, resumed, "private-question-three", "summary-three");
                assertTrue(messages(8).contains("member-note-two"));
                assertTrue(messages(8).contains("final-check"));
                if (kind == RuntimeKind.AGENTSCOPE) assertEquals(handle, handleFrom(9));
                assertEquals(1, registry.eventStore().sessionTranscript(chat.sessionId(), 0).stream()
                        .filter(e -> "tool.call".equals(e.type()) && TOOL.equals(e.payload().path("toolName").asText()))
                        .count());
                assertModels("lead", "worker", "worker", "lead", "lead", "worker", "lead", "lead", "worker", "lead");
            }
        }
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void authorizedPeersExchangeResultsBeforeTheLeadReplies(RuntimeKind kind) throws Exception {
        var spec = setup(kind, true);
        try (var db = openLocalDatabase(); var registry = registry(kind, origin)) {
            var chat = register(registry, spec, kind);
            delegate(kind, "worker-private-task");
            call("team_state_put", Map.of("key", "invoice", "value", Map.of("reference", "shared-ref-583")));
            call("sendMessage", Map.of("to_member", "reviewer", "content", "please-confirm-amount"));
            call("team_state_get", Map.of("key", "invoice"));
            answer("peer-result-17");
            answer("worker-approved");
            answer("lead-final");
            turn(registry, chat, "user-private-question", "lead-final");
            assertModels("lead", "worker", "worker", "reviewer", "reviewer", "worker", "lead");
            assertTrue(offered(2, "sendMessage"));
            assertNoDelegation(1);
            assertNoDelegation(3);
            assertFalse(offered(3, "sendMessage"), "no other idle peer is eligible");
            assertFalse(offered(3, TOOL), "peer must not inherit sender's skill");
            assertTrue(messages(3).contains("please-confirm-amount"));
            assertTrue(messages(3).contains("Reviewer instructions"));
            assertFalse(messages(3).contains("user-private-question"));
            assertFalse(messages(3).contains("worker-private-task"));
            assertFalse(messages(3).contains("Worker instructions"));
            assertTrue(lastToolResult(4).contains("shared-ref-583"));
            assertTrue(lastToolResult(5).contains("peer-result-17"));
            assertTrue(lastToolResult(6).contains("worker-approved"));
            var replies = registry.eventStore().sessionTranscript(chat.sessionId(), 0).stream()
                    .filter(e -> "agent.message".equals(e.type())).toList();
            assertEquals(1, replies.size());
            assertEquals("lead-final", replies.get(0).payload().path("text").asText());
        }
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void failedLeadTurnRollsBackMemberAndSharedDataTogether(RuntimeKind kind) throws Exception {
        var spec = setup(kind, false);
        try (var db = openLocalDatabase()) {
            RuntimeChatSession chat;
            try (var registry = registry(kind, origin)) {
                chat = register(registry, spec, kind);
                delegate(kind, "original-task");
                call("team_state_put", Map.of("key", "progress", "value", Map.of("stage", "saved-stage")));
                answer("saved-member-result");
                answer("saved-summary");
                turn(registry, chat, "first-question", "saved-summary");

                // The member completes its work before the caller attempts an unapproved tool.
                delegate(kind, "failed-task");
                call("team_state_put", Map.of("key", "progress", "value", Map.of("stage", "failed-stage")));
                answer("failed-member-result");
                call("unapproved_tool", Map.of());
                var events = registry.eventStore();
                var receipt = registry.engine(kind).submitTurn(chat, spec, "failed-question", events);
                var run = receipt.path("runId").asText();
                var done = new CompletableFuture<String>();
                try (var sub = events.subscribe(chat.sessionId(), receipt.path("inputEventSeq").asLong(), event -> {
                    if (run.equals(event.runId()) && TERMINALS.contains(event.type())) done.complete(event.type());
                })) {
                    assertEquals("session.run_failed", done.get(90, TimeUnit.SECONDS));
                }
                assertTrue(lastToolResult(6).contains("failed-stage"));
                assertTrue(lastToolResult(7).contains("failed-member-result"));
            }
            try (var registry = registry(kind, origin)) {
                delegate(kind, "resume-saved-task");
                call("team_state_get", Map.of("key", "progress"));
                answer("restored-result");
                answer("restored-summary");
                turn(registry, resolve(registry, chat, spec), "third-question", "restored-summary");
                assertModels("lead", "worker", "worker", "lead", "lead", "worker", "worker", "lead",
                        "lead", "worker", "worker", "lead");
                assertTrue(messages(9).contains("saved-member-result"));
                assertTrue(lastToolResult(10).contains("saved-stage"));
                for (int i = 8; i < requests.size(); i++) assertFalse(messages(i).contains("failed-"));
            }
        }
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void sharedDataSurvivesRestartButNeverEntersAnotherChat(RuntimeKind kind) throws Exception {
        var spec = setup(kind, false);
        try (var db = openLocalDatabase()) {
            RuntimeChatSession chat;
            RuntimeChatSession other;
            try (var registry = registry(kind, origin)) {
                chat = register(registry, spec, kind);
                other = registry.createChat("tenant", "space", spec.id(), "B", kind.id(), OWNER);
                delegate(kind, "collect-data");
                call("team_state_put", Map.of("key", "order", "value", Map.of(
                        "reference", "private-ref-927", "review", Map.of("approved", true))));
                answer("member-done");
                answer("lead-done");
                turn(registry, chat, "first-question", "lead-done");
                assertTrue(offered(1, "team_state_put"));
                assertFalse(offered(1, "sendMessage"), "supervisor mode does not allow peer messaging");
            }
            try (var registry = registry(kind, origin)) {
                call("team_state_get", Map.of("key", "order"));
                answer("read-complete");
                turn(registry, resolve(registry, chat, spec), "check-data", "read-complete");
                assertTrue(offered(4, "team_state_get"));
                String result = lastToolResult(5);
                assertTrue(result.contains("private-ref-927") && result.contains("approved") && result.contains("true"));
                delegate(kind, "new-task");
                call("team_state_get", Map.of("key", "order"));
                answer("no-data");
                answer("clean");
                turn(registry, resolve(registry, other, spec), "unrelated-question", "clean");
                assertModels("lead", "worker", "worker", "lead", "lead", "lead", "lead", "worker", "worker", "lead");
                assertFalse(lastToolResult(8).contains("private-ref-927"));
                for (int i = 6; i < requests.size(); i++) {
                    assertFalse(messages(i).contains("private-ref-927"));
                    assertFalse(messages(i).contains("collect-data"));
                    assertFalse(messages(i).contains("member-done"));
                }
            }
        }
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void nativeMemberInterventionsAreRecorded(RuntimeKind kind) throws Exception {
        var spec = setup(kind, true);
        try (var db = openLocalDatabase(); var registry = registry(kind, origin)) {
            var chat = register(registry, spec, kind);
            for (int i = 0; i < 2; i++) {
                delegate(kind, "verify same input");
                answer("same observation");
            }
            delegate(kind, "verify same input");
            answer("lead-replanned");
            turn(registry, chat, "request", "lead-replanned");
            assertModels("lead", "worker", "lead", "worker", "lead", "lead");
            assertTrue(lastToolResult(4).contains(LoopGuard.REPLAN));
            assertTrue(lastToolResult(5).contains(LoopGuard.BLOCKED));
            var actions = registry.eventStore().list(chat.sessionId(), 0, 100).stream()
                    .filter(e -> "span.loop_intervention".equals(e.type()))
                    .map(RuntimeEvent::payload).toList();
            assertEquals(List.of("replan", "blocked"), actions.stream().map(e -> e.path("loop_action").asText()).toList());
            for (var action : actions) {
                assertEquals("worker", action.path("member_key").asText());
                assertFalse(action.path("toolCallId").asText().isBlank());
                assertFalse(action.toString().contains("verify same input"));
            }
        }
    }

    @ParameterizedTest @EnumSource(value = RuntimeKind.class, names = {"AGENTSCOPE", "PI"})
    void nativePlanChangesDoNotResetStagnation(RuntimeKind kind) throws Exception {
        ObjectNode raw = setup(kind, true).rawDefinition().deepCopy();
        raw.put("maxIters", 10);
        var files = raw.withObject("/definitionFiles");
        var config = (ObjectNode) JSON.readTree(files.path(TeamBinding.FILE).asText());
        files.put(TeamBinding.FILE, config.put("mode", "plan").toString());
        var spec = MultiRuntimeHttpServer.pinnedSpec("tenant", "space", "agent", "notes", "Notes", raw, new LinkedHashMap<>());
        try (var db = openLocalDatabase(); var registry = registry(kind, origin)) {
            var chat = register(registry, spec, kind);
            String tool = kind == RuntimeKind.PI ? "update_plan" : "todo_write";
            for (int i = 0; i < 7; i++)
                call(tool, Map.of("todos", List.of(Map.of("content", "plan " + (i % 2), "status", "pending"))));
            assertEquals("RUNTIME_LOOP_STALLED", failure(registry, chat, spec).payload().path("code").asText());
            assertEquals(7, requests.size());
            assertTrue(messages(4).contains(LoopGuard.REPLAN));
            var actions = registry.eventStore().list(chat.sessionId(), 0, 100).stream()
                    .filter(e -> "span.loop_intervention".equals(e.type()) && tool.equals(e.payload().path("toolName").asText()))
                    .map(e -> e.payload().path("loop_action").asText()).toList();
            assertEquals(List.of("replan", "replan", "replan", "blocked"), actions);
        }
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void repeatedToolWithFreshIdsIsBlockedBeforeThirdExecution(RuntimeKind kind) throws Exception {
        var spec = setup(kind, true);
        try (var db = openLocalDatabase(); var registry = registry(kind, origin)) {
            var chat = register(registry, spec, kind);
            for (int i = 0; i < 4; i++) call("team_state_get", Map.of("key", "missing"));
            var terminal = failure(registry, chat, spec);
            assertEquals("RUNTIME_LOOP_STALLED", terminal.payload().path("code").asText());
            assertEquals(4, requests.size());
            assertTrue(lastToolResult(2).contains(LoopGuard.REPLAN));
            assertTrue(lastToolResult(3).contains(LoopGuard.BLOCKED));
            assertEquals(2, registry.eventStore().sessionTranscript(chat.sessionId(), 0).stream()
                    .filter(e -> "tool.call".equals(e.type())).count());
        }
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void stalledMemberReturnsToLeadWithoutLosingTheWholeTurn(RuntimeKind kind) throws Exception {
        var spec = setup(kind, true);
        try (var db = openLocalDatabase(); var registry = registry(kind, origin)) {
            var chat = register(registry, spec, kind);
            delegate(kind, "find missing reference");
            for (int i = 0; i < 3; i++) call("team_state_get", Map.of("key", "missing"));
            answer("lead-replanned");
            turn(registry, chat, "request", "lead-replanned");
            assertTrue(lastToolResult(4).contains(LoopGuard.TAKEOVER));
            assertEquals(2, registry.eventStore().sessionTranscript(chat.sessionId(), 0).stream()
                    .filter(e -> "tool.call".equals(e.type()) && "team_state_get".equals(e.payload().path("toolName").asText())).count());
        }
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void completionRequiresActualMemberResultAndCannotReuseLastTurn(RuntimeKind kind) throws Exception {
        var original = setup(kind, true);
        ObjectNode raw = original.rawDefinition().deepCopy();
        raw.withObject("/definitionFiles").put(TaskAcceptance.FILE, "{\"members\":[\"worker\"]}");
        var spec = MultiRuntimeHttpServer.pinnedSpec("tenant", "space", "agent", "notes", "Notes", raw, new LinkedHashMap<>());
        try (var db = openLocalDatabase(); var registry = registry(kind, origin)) {
            var chat = register(registry, spec, kind);
            delegate(kind, "do work");
            answer("worker receipt");
            answer("passed");
            turn(registry, chat, "request", "passed");
            assertTrue(messages(0).contains("Outstanding delivery checks"));
            answer("claimed");
            var terminal = failure(registry, chat, spec);
            assertEquals("RUNTIME_ACCEPTANCE_FAILED", terminal.payload().path("code").asText());
            assertEquals("failed", terminal.payload().path("business_status").asText());
            assertFalse(registry.eventStore().sessionTranscript(chat.sessionId(), 0).stream().anyMatch(e ->
                    terminal.runId().equals(e.runId()) && ("agent.output.delta".equals(e.type())
                            || "agent.message".equals(e.type()))));
        }
    }

    @ParameterizedTest @EnumSource(value = RuntimeKind.class, names = {"AGENTSCOPE", "PI"})
    void completionRequiresNativePlanReceipt(RuntimeKind kind) throws Exception {
        var original = setup(kind, true);
        ObjectNode raw = original.rawDefinition().deepCopy();
        var files = raw.withObject("/definitionFiles");
        files.put(TaskAcceptance.FILE, "{\"requirePlanCompletion\":true}");
        var config = (ObjectNode) JSON.readTree(files.path(TeamBinding.FILE).asText());
        files.put(TeamBinding.FILE, config.put("mode","plan").toString());
        var spec = MultiRuntimeHttpServer.pinnedSpec("tenant", "space", "agent", "notes", "Notes", raw, new LinkedHashMap<>());
        try (var db = openLocalDatabase(); var registry = registry(kind, origin)) {
            var chat = register(registry, spec, kind);
            String tool = kind == RuntimeKind.PI ? "update_plan" : "todo_write";
            call(tool, Map.of("todos", List.of(Map.of("content", "check reports", "status", "completed"))));
            answer("verified");
            turn(registry, chat, "request", "verified");
            assertFalse(messages(1).contains("Outstanding delivery checks"));
            call(tool, Map.of("todos", List.of(Map.of("content", "check data", "status", "pending"))));
            answer("claimed");
            assertEquals("RUNTIME_ACCEPTANCE_FAILED", failure(registry, chat, spec).payload().path("code").asText());
        }
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void stalledModelYieldsTeamTimeoutWithoutRetry(RuntimeKind kind) throws Exception {
        var spec = setup(kind, true, 8000);
        try (var db = openLocalDatabase(); var registry = registry(kind, origin)) {
            var chat = register(registry, spec, kind);
            stall = true;
            try {
                var terminal = failure(registry, chat, spec);
                assertEquals(0, slowRequest.getCount(), "model did not receive request");
                assertEquals(1, requests.size());
                assertEquals("TEAM_EXECUTION_TIMEOUT", terminal.payload().path("code").asText());
            } finally {
                releaseModel.countDown();
            }
        }
    }

    private RuntimeEvent failure(RuntimeRegistry registry, RuntimeChatSession chat,
            RuntimeAgentSpec spec) throws Exception {
        var events = registry.eventStore();
        var receipt = registry.engine(chat.runtimeKind()).submitTurn(chat, spec, "bounded-request", events);
        var run = receipt.path("runId").asText();
        var done = new CompletableFuture<RuntimeEvent>();
        try (var sub = events.subscribe(chat.sessionId(), receipt.path("inputEventSeq").asLong(), event -> {
            if (run.equals(event.runId()) && TERMINALS.contains(event.type())) done.complete(event);
        })) {
            var terminal = done.get(25, TimeUnit.SECONDS);
            assertEquals("session.run_failed", terminal.type());
            return terminal;
        }
    }

    private RuntimeAgentSpec setup(RuntimeKind kind, boolean peers) throws Exception {
        return setup(kind, peers, 90000);
    }

    private RuntimeAgentSpec setup(RuntimeKind kind, boolean peers, int timeoutMs) throws Exception {
        requireNativeWorker(kind);
        assumeTrue(mysqlFile == null && redisFile == null);
        stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", this::reply);
        stub.start();
        origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        ObjectNode lead = team(origin, true).rawDefinition().deepCopy();
        var files = (ObjectNode) lead.get("definitionFiles");
        var policy = (ObjectNode) JSON.readTree(files.get(TeamBinding.FILE).asText());
        policy.put("timeoutMs", timeoutMs).put("mode", "react").put("collaboration", peers ? "teams" : "supervisor");
        files.put(TeamBinding.FILE, policy.toString());
        // Keep the roster identical so the supervisor test really checks the collaboration policy.
        String file = "studio/fixed-team.json";
        var roster = (ObjectNode) JSON.readTree(files.get(file).asText());
        roster.put("timeoutMs", timeoutMs);
        var root = (ObjectNode) roster.at("/members/0");
        root.withArray("allowTargets").add("reviewer");
        var reviewer = roster.withArray("members").addObject().put("key", "reviewer");
        reviewer.putArray("allowTargets");
        ObjectNode peer = root.get("definition").deepCopy();
        peer.put("name", "Reviewer").put("role", "review totals").put("system", "Reviewer instructions")
                .put("model", pin(origin, "reviewer-model"));
        reviewer.set("definition", peer);
        files.put(file, roster.toString());
        return MultiRuntimeHttpServer.pinnedSpec("tenant", "space", "agent", "notes", "Notes",
                lead, new LinkedHashMap<>());
    }

    private RuntimeChatSession register(RuntimeRegistry registry, RuntimeAgentSpec spec, RuntimeKind kind)
            throws Exception {
        registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
        return registry.createChat("tenant", "space", spec.id(), "A", kind.id(), OWNER);
    }

    private String messages(int index) {
        return requests.get(index).path("messages").toString();
    }

    private String lastToolResult(int index) {
        var history = requests.get(index).path("messages");
        for (int i = history.size() - 1; i >= 0; i--) {
            var message = history.get(i);
            if ("tool".equals(message.path("role").asText())) return message.path("content").asText();
        }
        return fail("No tool result in model request " + index);
    }

    private String handleFrom(int index) {
        var matcher = AGENT_KEY.matcher(lastToolResult(index));
        assertTrue(matcher.find(), "missing native spawn handle");
        return matcher.group(1);
    }

    private boolean offered(int index, String name) {
        for (var tool : requests.get(index).path("tools"))
            if (name.equals(tool.at("/function/name").asText())) return true;
        return false;
    }

    private void assertNoDelegation(int index) {
        for (String tool : List.of("agent_spawn", "agent_send", "subagent", "member_0", "member_1"))
            assertFalse(offered(index, tool), tool);
    }

    private void assertModels(String... actors) {
        assertEquals(Arrays.stream(actors).map(actor -> actor + "-model").toList(),
                requests.stream().map(r -> r.path("model").asText()).toList());
        assertTrue(replies.isEmpty());
    }

    private void delegate(RuntimeKind kind, String task) {
        if (kind == RuntimeKind.GOOGLE_ADK) call("member_0", Map.of("request", task));
        else call(kind == RuntimeKind.AGENTSCOPE ? "agent_spawn" : "subagent", Map.of("agent_id", "worker", "task", task));
    }

    private void call(String name, Map<String, ?> arguments) {
        var message = JSON.createObjectNode().put("role", "assistant");
        message.putArray("tool_calls").addObject().put("type", "function").putObject("function")
                .put("name", name).put("arguments", JSON.valueToTree(arguments).toString());
        replies.add(message);
    }

    private void answer(String text) {
        replies.add(JSON.createObjectNode().put("role", "assistant").put("content", text));
    }

    private void reply(HttpExchange exchange) throws IOException {
        try (exchange) {
            requests.add(JSON.readTree(exchange.getRequestBody()));
            if (stall) {
                slowRequest.countDown();
                try {
                    releaseModel.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            var message = replies.poll();
            if (message == null) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            if (message.has("tool_calls")) ((ObjectNode) message.at("/tool_calls/0")).put("id", "call-" + requests.size());
            var body = JSON.createObjectNode();
            var choice = body.putArray("choices").addObject();
            choice.put("finish_reason", message.has("tool_calls") ? "tool_calls" : "stop");
            choice.set("message", message);
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
