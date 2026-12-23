package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionConversation.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Native AgentScope 2.0.5 middleware and state with a controlled model transport. */
class HarnessCompactionTest {
    @TempDir Path root;

    @Test void nativeSummaryReplacesOlderMessagesAndSurvivesRestoration() throws Exception {
        byte[] saved;
        var calls = new ArrayList<String>();
        try (var worker = new SessionConversation(root)) {
            worker.restore(longHistory());
            var turn = worker.turn(input("now", true), frame -> {
                calls.add(frame.path("op").textValue());
                var messages = frame.path("messages");
                if ("summarize".equals(frame.path("op").textValue())) {
                    assertEquals(1, messages.size());
                    assertEquals("user", messages.at("/0/role").asText());
                    assertTrue(messages.toString().contains("older-request-0"));
                    assertFalse(messages.toString().contains("private-system-prompt"));
                    assertFalse(messages.toString().contains("older-request-24"));
                    return reply(frame, "native-brief");
                }
                assertTrue(messages.toString().contains("native-brief"));
                assertTrue(messages.toString().contains("older-request-24"));
                assertFalse(messages.toString().contains("older-request-0"));
                return reply(frame, "current-answer");
            });
            assertEquals(List.of("summarize", "model"), calls);
            assertEquals("current-answer", turn.get("output").asText());
            saved = worker.checkpoint();
        }
        var history = ConversationCheckpoint.decode(saved).history();
        assertEquals(ConversationCompactor.SUMMARY_MSG_NAME, history.path(0).path("name").asText());
        assertTrue(history.size() < 50);
        assertFalse(history.toString().contains(root.toString()));
        assertFalse(history.toString().contains("private-system-prompt"));
        try (var worker = new SessionConversation(root)) {
            worker.restore(saved);
            var turn = worker.turn(input("next", true), frame -> {
                assertEquals("model", frame.path("op").asText());
                var messages = frame.path("messages").toString();
                assertTrue(messages.contains("native-brief"));
                assertTrue(messages.contains("current-answer"));
                assertFalse(messages.contains("older-request-0"));
                return reply(frame, "next-answer");
            });
            assertEquals("next-answer", turn.get("output").asText());
        }
    }

    @Test void legacyWorkerDoesNotRequestSummary() throws Exception {
        try (var worker = new SessionConversation(root)) {
            worker.restore(longHistory());
            worker.turn(input("now", false), frame -> {
                assertEquals("model", frame.path("op").asText());
                assertTrue(frame.path("messages").toString().contains("older-request-0"));
                return reply(frame, "answer");
            });
            assertEquals(52, ConversationCheckpoint.decode(worker.checkpoint()).history().size());
        }
    }

    @Test void pausedWorkspaceDisablesNativeSummaryWithoutDroppingHistoryOrTheOverride() throws Exception {
        var request = input("now", true);
        request.withObject("/init").put("compactionPaused", true)
                .putObject("harnessCompaction").put("triggerMessages", 51);
        byte[] saved;
        try (var worker = new SessionConversation(root)) {
            worker.restore(longHistory());
            worker.turn(request, frame -> {
                assertEquals("model", frame.path("op").asText());
                assertTrue(frame.path("messages").toString().contains("older-request-0"));
                return reply(frame, "normal");
            });
            saved = worker.checkpoint();
        }
        var calls = new ArrayList<String>();
        try (var worker = new SessionConversation(root)) {
            worker.restore(saved);
            var next = input("again", true);
            next.withObject("/init").putObject("harnessCompaction").put("triggerMessages", 51);
            worker.turn(next, frame -> {
                calls.add(frame.path("op").asText());
                return reply(frame, "normal");
            });
        }
        assertEquals(List.of("summarize", "model"), calls);
    }

    @Test void nativeTriggerOverridesRetainZeroAndRespectMessageCount() throws Exception {
        for (int threshold : List.of(0, 52, 51)) {
            var calls = new ArrayList<String>();
            var request = input("now", true);
            request.withObject("/init").putObject("harnessCompaction").put("triggerMessages", threshold);
            try (var worker = new SessionConversation(root)) {
                worker.restore(longHistory());
                worker.turn(request, frame -> {
                    calls.add(frame.path("op").textValue());
                    return reply(frame, "approved");
                });
                assertEquals(threshold == 51 ? List.of("summarize", "model") : List.of("model"), calls);
            }
        }
    }

    @Test void rejectsForeignOrInvalidNativeSettingsBeforeCallingTheModel() throws Exception {
        for (String value : List.of(
                "{\"harnessCompaction\":{\"triggerMessages\":-1}}",
                "{\"harnessCompaction\":{\"triggerMessages\":4097}}",
                "{\"harnessCompaction\":{\"triggerMessages\":\"50\"}}",
                "{\"harnessCompaction\":{\"triggerMessages\":50,\"model\":\"override\"}}",
                "{\"harnessCompaction\":{\"triggerMessages\":50},\"nativeCompaction\":false}",
                "{\"adkCompaction\":{\"compactionInterval\":8,\"overlapSize\":0}}")) {
            var request = input("now", true);
            request.withObject("/init").setAll((ObjectNode) JSON.readTree(value));
            try (var worker = new SessionConversation(root)) {
                assertThrows(IllegalArgumentException.class, () ->
                        worker.turn(request, frame -> fail("unexpected model callback")));
            }
        }
    }

    @Test void summaryMustNotInvokeToolsOrCompleteTurn() throws Exception {
        var calls = new ArrayList<String>();
        try (var worker = new SessionConversation(root)) {
            worker.restore(longHistory());
            assertThrows(Exception.class, () -> worker.turn(input("now", true), frame -> {
                calls.add(frame.path("op").textValue());
                var result = reply(frame, "unexpected");
                result.withObject("/value").withArray("toolCalls").addObject().put("name", "not-granted");
                return result;
            }));
            assertEquals(List.of("summarize"), calls);
            assertThrows(IllegalArgumentException.class, worker::checkpoint);
        }
    }

    private static ObjectNode input(String text, boolean nativeCompaction) {
        var request = JSON.createObjectNode().put("op", "turn").put("runtime", "agentscope")
                .put("id", UUID.randomUUID().toString().replace("-", "")).put("text", text);
        var init = request.putObject("init").put("maxIters", 1).put("systemPrompt", "private-system-prompt");
        init.putArray("tools");
        if (nativeCompaction) init.put("nativeCompaction", true);
        return request;
    }

    private static ObjectNode reply(ObjectNode frame, String text) {
        var result = JSON.createObjectNode().put("op", "result").put("id", frame.path("id").textValue());
        result.putObject("value").put("text", text).put("reasoning", "")
                .put("finishReason", "stop").putArray("toolCalls");
        return result;
    }

    private static byte[] longHistory() throws Exception {
        var history = JSON.createArrayNode();
        for (int i = 0; i < 25; i++) {
            var user = Msg.builder().role(MsgRole.USER).textContent("older-request-" + i).build();
            var answer = Msg.builder().role(MsgRole.ASSISTANT)
                    .textContent("previous-answer-" + i + " extra text".repeat(10)).build();
            history.add(JSON.readTree(JsonUtils.getJsonCodec().toJson(user)));
            history.add(JSON.readTree(JsonUtils.getJsonCodec().toJson(answer)));
        }
        return new ConversationCheckpoint(RuntimeKind.AGENTSCOPE.engineId(), history).encode();
    }
}
