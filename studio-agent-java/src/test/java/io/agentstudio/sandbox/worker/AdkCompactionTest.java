package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionConversation.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.events.Event;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Native ADK Runner and summarizer with controlled in-process model replies. */
class AdkCompactionTest {
    @TempDir Path root;

    @Test void summaryIsAnAdkEventAndReplacesOlderContextAcrossFreshWorkers() throws Exception {
        var requests = new ArrayList<ObjectNode>();
        byte[] saved = null;
        for (int i = 1; i <= 5; i++) {
            saved = turn(saved, input(i, true, 2, 0), requests);
            var history = ConversationCheckpoint.decode(saved).history();
            assertFalse(history.toString().contains("private-system-prompt"));
            if (i % 2 == 0) {
                assertTrue(history.toString().contains("request-1"));
                assertTrue(history.toString().contains("answer-" + i));
                var summary = Event.fromJson(history.get(history.size() - 1).toString())
                        .actions().compaction().orElseThrow();
                assertEquals("brief-" + i, summary.compactedContent().parts().orElseThrow()
                        .get(0).text().orElseThrow());
            }
        }
        assertEquals(List.of("model", "model", "summarize", "model", "model", "summarize", "model"),
                requests.stream().map(r -> r.get("op").asText()).toList());
        var summary = requests.get(2).get("messages");
        assertEquals(1, summary.size());
        assertEquals("user", summary.at("/0/role").asText());
        assertTrue(summary.toString().contains("request-1"));
        assertTrue(summary.toString().contains("answer-2"));
        assertFalse(summary.toString().contains("private-system-prompt"));
        var followup = requests.get(3).get("messages").toString();
        assertTrue(followup.contains("brief-2"));
        assertTrue(followup.contains("request-3"));
        assertFalse(followup.contains("request-1"));
        var last = requests.get(6).get("messages").toString();
        assertTrue(last.contains("brief-2"));
        assertTrue(last.contains("brief-4"));
        assertFalse(last.contains("request-3"));
    }

    @Test void overlapIsAppliedByAdkToTheNextSummaryWindow() throws Exception {
        var requests = new ArrayList<ObjectNode>();
        byte[] saved = null;
        for (int i = 1; i <= 6; i++) saved = turn(saved, input(i, true, 2, 1), requests);
        var summaries = requests.stream().filter(r -> "summarize".equals(r.get("op").asText())).toList();
        assertEquals(3, summaries.size());
        for (int index = 1; index <= 2; index++) {
            var window = summaries.get(index).get("messages").toString();
            assertFalse(window.contains("request-" + (2 * index - 1)));
            assertTrue(window.contains("request-" + (2 * index)));
            assertTrue(window.contains("request-" + (2 * index + 1)));
            assertTrue(window.contains("request-" + (2 * index + 2)));
        }
    }

    @Test void executionDefaultsToEightInvocationsAndLegacyCallsStayUnchanged() throws Exception {
        for (boolean enabled : List.of(true, false)) {
            var requests = new ArrayList<ObjectNode>();
            byte[] saved = null;
            for (int i = 1; i <= 8; i++) {
                saved = turn(saved, input(i, enabled, 0, 0), requests);
                assertEquals(i == 8 && enabled ? 9 : i, requests.size());
            }
            assertEquals(enabled ? "summarize" : "model", requests.get(requests.size() - 1).get("op").asText());
        }
    }

    @Test void toolCallsAndObservationsBelongToOneInvocationAndDoNotReplay() throws Exception {
        var first = input(1, true, 1, 0);
        first.withObject("/init").put("maxIters", 2).withArray("tools").addObject()
                .put("name", "read_fixture").put("description", "private-tool-description")
                .putObject("parametersSchema").put("type", "object")
                .putObject("properties").putObject("sample").put("type", "string");
        var requests = new ArrayList<ObjectNode>();
        byte[] saved;
        try (var worker = new SessionConversation(root)) {
            var result = worker.turn(first, frame -> {
                requests.add(frame);
                if (requests.size() == 1) {
                    var response = reply(frame, "");
                    response.withObject("/value").put("finishReason", "tool_calls").withArray("toolCalls")
                            .addObject().put("id", "call_1").put("name", "read_fixture")
                            .put("argumentsJson", "{\"sample\":\"ice\"}");
                    return response;
                }
                if ("tool".equals(frame.get("op").asText())) {
                    return JSON.createObjectNode().put("op", "result").put("id", frame.get("id").asText())
                            .put("value", "observed-ice");
                }
                return reply(frame, "summarize".equals(frame.get("op").asText()) ? "brief-1" : "answer-1");
            });
            assertEquals("answer-1", result.get("output").asText());
            saved = worker.checkpoint();
        }
        assertEquals(List.of("model", "tool", "model", "summarize"),
                requests.stream().map(r -> r.get("op").asText()).toList());
        var summary = requests.get(3).get("messages").toString();
        assertTrue(summary.contains("observed-ice"));
        assertFalse(summary.contains("private-tool-description"));
        requests.clear();
        turn(saved, input(2, true, 1, 0), requests);
        assertEquals(List.of("model", "summarize"), requests.stream().map(r -> r.get("op").asText()).toList());
        var followup = requests.get(0).get("messages").toString();
        assertTrue(followup.contains("brief-1"));
        assertFalse(followup.contains("observed-ice"));
    }

    @Test void summaryCannotRunToolsOrReplaceTheLastGoodCheckpoint() throws Exception {
        byte[] saved = turn(null, input(1, true, 2, 0), new ArrayList<>());
        var ops = new ArrayList<String>();
        try (var worker = new SessionConversation(root)) {
            worker.restore(saved);
            assertThrows(Exception.class, () -> worker.turn(input(2, true, 2, 0), frame -> {
                var op = frame.get("op").asText();
                ops.add(op);
                var result = reply(frame, "answer");
                if (op.equals("summarize")) {
                    result.withObject("/value").withArray("toolCalls").addObject().put("name", "unapproved");
                }
                return result;
            }));
            assertEquals(List.of("model", "summarize"), ops);
            assertThrows(IllegalArgumentException.class, worker::checkpoint);
        }
        var requests = new ArrayList<ObjectNode>();
        turn(saved, input(3, true, 2, 0), requests);
        assertTrue(requests.get(0).get("messages").toString().contains("request-1"));
        assertFalse(requests.get(0).get("messages").toString().contains("request-2"));
    }

    @Test void pausedWorkspaceCanReadItsExistingSummaryButDoesNotGenerateANewOne() throws Exception {
        var requests = new ArrayList<ObjectNode>();
        var saved = turn(null, input(1, true, 1, 0), requests);
        var paused = input(2, true, 1, 0);
        paused.withObject("/init").put("compactionPaused", true);
        saved = turn(saved, paused, requests);
        assertEquals(3, requests.size());
        assertEquals("model", requests.get(2).get("op").asText());
        assertTrue(requests.get(2).get("messages").toString().contains("brief-1"));
        turn(saved, input(3, true, 1, 0), requests);
        assertEquals(5, requests.size());
        assertEquals("summarize", requests.get(4).get("op").asText());
    }

    @Test void disabledOrMalformedCompactionNeverReachesTheModel() throws Exception {
        byte[] saved = turn(null, input(1, true, 1, 0), new ArrayList<>());
        for (var request : List.of(input(2, false, 0, 0), input(2, false, 2, 0),
                input(2, true, -1, 0), input(2, true, 101, 0), input(2, true, 2, -1),
                input(2, true, 2, 2))) {
            try (var worker = new SessionConversation(root)) {
                worker.restore(saved);
                assertThrows(IllegalArgumentException.class, () ->
                        worker.turn(request, frame -> fail("unexpected model callback")));
            }
        }
    }

    @Test void summaryAloneCannotProveThatATurnFinished() throws Exception {
        byte[] saved = turn(null, input(1, true, 1, 0), new ArrayList<>());
        var checkpoint = ConversationCheckpoint.decode(saved);
        var history = checkpoint.history();
        history.remove(history.size() - 2);
        try (var worker = new SessionConversation(root)) {
            worker.restore(new ConversationCheckpoint(checkpoint.engine(), history).encode());
            assertThrows(IllegalArgumentException.class, () ->
                    worker.turn(input(2, true, 1, 0), frame -> fail("unexpected model callback")));
        }
    }

    private byte[] turn(byte[] checkpoint, ObjectNode input, List<ObjectNode> requests) throws Exception {
        var number = input.get("text").asText().substring("request-".length());
        try (var worker = new SessionConversation(root)) {
            if (checkpoint != null) worker.restore(checkpoint);
            var result = worker.turn(input, frame -> {
                requests.add(frame);
                return reply(frame, ("model".equals(frame.get("op").asText()) ? "answer-" : "brief-") + number);
            });
            assertEquals("answer-" + number, result.get("output").asText());
            return worker.checkpoint();
        }
    }

    private static ObjectNode input(int number, boolean enabled, int interval, int overlap) {
        var request = JSON.createObjectNode().put("op", "turn").put("runtime", "google-adk")
                .put("id", UUID.randomUUID().toString().replace("-", "")).put("text", "request-" + number);
        var init = request.putObject("init").put("maxIters", 1).put("systemPrompt", "private-system-prompt");
        init.putArray("tools");
        if (enabled) init.put("nativeCompaction", true);
        if (interval != 0) init.putObject("adkCompaction")
                .put("compactionInterval", interval).put("overlapSize", overlap);
        return request;
    }

    private static ObjectNode reply(ObjectNode frame, String text) {
        var result = JSON.createObjectNode().put("op", "result").put("id", frame.path("id").textValue());
        result.putObject("value").put("text", text).put("reasoning", "")
                .put("finishReason", "stop").putArray("toolCalls");
        return result;
    }
}
