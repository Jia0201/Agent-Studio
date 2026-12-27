package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionConversation.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Real engine loops with an in-process, controlled model and read-only tool callback. */
class SessionConversationCheckpointTest {
    @TempDir Path root;

    @Test
    void harnessAndItsCompactionModelUseTheSamePinnedWindow() throws Exception {
        for (int window : new int[] {0, 8192, 131072}) {
            try (var worker = new SessionConversation(root)) {
                var init = (ObjectNode) turn(RuntimeKind.AGENTSCOPE, "first", true).get("init");
                if (window > 0) init.put("contextWindow", window);
                worker.prepare(RuntimeKind.AGENTSCOPE.id(), init);
                assertEquals(window, new HarnessRpcModel(worker).getContextWindowSize());
                assertEquals(window, new HarnessRpcModel.Summary(worker).getContextWindowSize());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void reusesSessionWithFreshCallbackAndCommittedToolHistory(RuntimeKind kind) throws Exception {
        try (var worker = new SessionConversation(root)) {
            var first = new Exchange(true);
            var request = turn(kind, "first", true);
            worker.prepare(kind.id(), request.remove("init"));
            assertTrue(first.ops.isEmpty());
            var starts = new ArrayList<String>();
            worker.turn(request, first, () -> starts.add("first"));
            byte[] checkpoint = worker.checkpoint();
            worker.clearTurnState();
            worker.resumeCommitted(checkpoint);
            var followup = new Exchange(false);
            var next = turn(kind, "second", true);
            next.remove("init");
            assertEquals("answer-second", worker.turn(next, followup, () -> starts.add("second"))
                    .path("output").asText());
            assertEquals(List.of("first", "second"), starts);
            assertEquals(List.of("model", "tool", "model"), first.ops);
            assertEquals(List.of("model"), followup.ops);
            assertEquals(5, followup.history.size());
            assertEquals("first", followup.history.get(0).path("content").asText());
        }
    }

    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void continuesNativeToolHistoryAcrossNewWorkersWithoutReplayingCalls(RuntimeKind kind) throws Exception {
        byte[] checkpoint;
        var first = new Exchange(true);
        try (var worker = new SessionConversation(root)) {
            var reply = worker.turn(turn(kind, "first", true), first);
            assertEquals("answer-first", reply.path("output").asText());
            assertEquals(List.of("model", "tool", "model"), first.ops);
            checkpoint = worker.checkpoint();
        }
        var encoded = new String(checkpoint, StandardCharsets.UTF_8);
        String idField = kind == RuntimeKind.AGENTSCOPE ? "session_id" : "userId";
        var initial = ConversationCheckpoint.decode(checkpoint).nativeState();
        if (kind != RuntimeKind.PI) {
            assertNotNull(initial);
            assertFalse(initial.path(idField).asText().isBlank());
        }
        assertFalse(encoded.contains("private-system-prompt"));
        assertFalse(encoded.contains("private-tool-description"));
        assertFalse(encoded.contains("unused-reasoning"));
        assertFalse(encoded.contains(root.toString()));
        for (String input : List.of("second", "third")) {
            var followup = new Exchange(false);
            try (var worker = new SessionConversation(root)) {
                worker.restore(checkpoint);
                // A new turn may no longer expose the old tool. Retain observations, not grants.
                var reply = worker.turn(turn(kind, input, false), followup);
                assertEquals("answer-" + input, reply.path("output").asText());
                assertEquals(List.of("model"), followup.ops);
                var history = followup.history;
                assertEquals(input.equals("second") ? 5 : 7, history.size());
                assertEquals("first", history.get(0).path("content").asText());
                JsonNode call = history.get(1).path("toolCalls").get(0);
                assertEquals("read_fixture", call.path("name").asText());
                assertEquals("ice", JSON.readTree(call.path("argumentsJson").asText()).path("sample").asText());
                assertEquals("tool", history.get(2).path("role").asText());
                assertFalse(call.path("id").asText().isBlank());
                assertEquals(call.path("id"), history.get(2).path("toolCallId"));
                assertTrue(history.get(2).path("content").asText().contains("雪糕"));
                assertEquals("answer-first", history.get(3).path("content").asText());
                assertEquals("second", history.get(4).path("content").asText());
                if ("third".equals(input)) {
                    assertEquals("answer-second", history.get(5).path("content").asText());
                    assertEquals("third", history.get(6).path("content").asText());
                }
                checkpoint = worker.checkpoint();
                if (initial != null) {
                    var resumed = ConversationCheckpoint.decode(checkpoint).nativeState();
                    assertEquals(initial.get(idField), resumed.get(idField));
                }
            }
        }
        try (var files = Files.list(root)) {
            assertEquals(0, files.count());
        }
    }

    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void revokedToolCannotExecuteOrReplaceLastGoodCheckpoint(RuntimeKind kind) throws Exception {
        byte[] checkpoint;
        try (var worker = new SessionConversation(root)) {
            worker.turn(turn(kind, "first", true), new Exchange(true));
            checkpoint = worker.checkpoint();
        }
        var denied = new Exchange(true);
        try (var worker = new SessionConversation(root)) {
            worker.restore(checkpoint);
            assertThrows(Exception.class, () -> worker.turn(turn(kind, "denied", false), denied));
            assertEquals(List.of("model"), denied.ops);
            assertThrows(IllegalArgumentException.class, worker::checkpoint);
        }
        var next = new Exchange(true);
        try (var worker = new SessionConversation(root)) {
            worker.restore(checkpoint);
            var reply = worker.turn(turn(kind, "after", true), next);
            assertEquals("answer-after", reply.path("output").asText());
            assertEquals(List.of("model", "tool", "model"), next.ops);
            assertEquals(7, next.history.size());
            // This fixture deliberately restarts the model's tool ID counter on each turn.
            assertEquals("call_fixture", next.history.get(5).at("/toolCalls/0/id").asText());
            assertEquals("call_fixture", next.history.get(6).path("toolCallId").asText());
            assertFalse(next.history.stream().anyMatch(msg -> "denied".equals(msg.path("content").asText())));
            assertTrue(worker.checkpoint().length > checkpoint.length);
        }
    }

    @Test
    void rejectsIncompleteDamagedOrMismatchedStateBeforeAnyCallback() throws Exception {
        byte[] checkpoint;
        try (var worker = new SessionConversation(root)) {
            assertThrows(IllegalArgumentException.class, worker::checkpoint);
            worker.turn(turn(RuntimeKind.PI, "first", false), new Exchange(false));
            checkpoint = worker.checkpoint();
            assertThrows(IllegalArgumentException.class, () -> worker.restore(checkpoint));
        }
        var callback = new Exchange(false);
        try (var worker = new SessionConversation(root)) {
            worker.restore(checkpoint);
            assertThrows(IllegalArgumentException.class,
                    () -> worker.turn(turn(RuntimeKind.GOOGLE_ADK, "second", false), callback));
            assertTrue(callback.ops.isEmpty());
        }
        try (var worker = new SessionConversation(root)) {
            var snapshot = ConversationCheckpoint.decode(checkpoint);
            assertFalse(snapshot.toString().contains("answer-first"));
            snapshot.history().remove(snapshot.history().size() - 1);
            worker.restore(snapshot.encode());
            assertThrows(IllegalArgumentException.class,
                    () -> worker.turn(turn(RuntimeKind.PI, "second", false), callback));
            assertTrue(callback.ops.isEmpty());
        }
        try (var worker = new SessionConversation(root)) {
            checkpoint[checkpoint.length / 2] ^= 1;
            assertThrows(IllegalArgumentException.class, () -> worker.restore(checkpoint));
            assertThrows(IllegalArgumentException.class,
                    () -> worker.turn(turn(RuntimeKind.PI, "second", false), callback));
            assertTrue(callback.ops.isEmpty());
        }
    }

    @Test
    void capsHistoryAndNeverCheckpointsAnOversizedModelRequest() throws Exception {
        try (var worker = new SessionConversation(root)) {
            assertThrows(SessionConversation.ContextLimitException.class,
                    () -> worker.restore(new byte[ConversationCheckpoint.MAX_BYTES + 1]));
        }
        var records = JSON.createArrayNode();
        for (int i = 0; i <= ConversationCheckpoint.MAX_RECORDS; i++) records.addObject().put("id", i);
        assertThrows(SessionConversation.ContextLimitException.class,
                () -> new ConversationCheckpoint(RuntimeKind.PI.engineId(), records));
        byte[] checkpoint;
        try (var worker = new SessionConversation(root)) {
            worker.turn(turn(RuntimeKind.PI, "a".repeat(550_000), false), request ->
                    result(request).set("value", response("ok")));
            checkpoint = worker.checkpoint();
        }
        var callback = new Exchange(false);
        try (var worker = new SessionConversation(root)) {
            worker.restore(checkpoint);
            assertThrows(SessionConversation.ContextLimitException.class,
                    () -> worker.turn(turn(RuntimeKind.PI, "b".repeat(550_000), false), callback));
            assertTrue(callback.ops.isEmpty());
            assertThrows(IllegalArgumentException.class, worker::checkpoint);
        }
    }

    private static ObjectNode turn(RuntimeKind kind, String text, boolean enableTool) {
        var request = JSON.createObjectNode().put("op", "turn").put("runtime", kind.id())
                .put("text", text).put("id", UUID.randomUUID().toString().replace("-", ""));
        var tools = request.putObject("init").put("maxIters", 4)
                .put("systemPrompt", "private-system-prompt").putArray("tools");
        if (enableTool) {
            tools.addObject().put("name", "read_fixture").put("description", "private-tool-description")
                    .putObject("parametersSchema").put("type", "object")
                    .putObject("properties").putObject("sample").put("type", "string");
        }
        return request;
    }

    private static ObjectNode result(ObjectNode request) {
        return JSON.createObjectNode().put("op", "result").put("id", request.path("id").asText());
    }

    private static ObjectNode response(String text) {
        var value = JSON.createObjectNode().put("text", text).put("reasoning", "unused-reasoning")
                .put("finishReason", "stop");
        value.putArray("toolCalls");
        return value;
    }

    private static final class Exchange implements SessionConversation.Exchange {
        final List<String> ops = new ArrayList<>();
        final List<JsonNode> history = new ArrayList<>();
        final boolean enableTool;

        Exchange(boolean enableTool) { this.enableTool = enableTool; }

        @Override
        public ObjectNode reply(ObjectNode request) {
            var op = request.path("op").asText();
            ops.add(op);
            if ("tool".equals(op)) return result(request).put("value", "雪糕");
            history.clear();
            request.path("messages").forEach(message -> {
                if (!"system".equals(message.path("role").asText())) history.add(message);
            });
            if (enableTool && ops.size() == 1) {
                var value = response("").put("finishReason", "tool_calls");
                value.withArray("toolCalls").addObject().put("id", "call_fixture").put("name", "read_fixture")
                        .put("argumentsJson", "{\"sample\":\"ice\"}");
                return result(request).set("value", value);
            }
            String text = history.stream().filter(message -> "user".equals(message.path("role").asText()))
                    .reduce((previous, current) -> current).orElseThrow().path("content").asText();
            return result(request).set("value", response("answer-" + text));
        }
    }
}
