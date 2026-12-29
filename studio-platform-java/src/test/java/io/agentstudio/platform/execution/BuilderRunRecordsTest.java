package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;

import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

class BuilderRunRecordsTest {
    private static ArrayNode run() {
        var events = JSON.createArrayNode();
        events.addObject().put("seq", 1).put("type", "session.run_started")
                .putObject("payload").put("run_id", "run");
        return events;
    }

    @Test
    void missingModelEvidenceAndHistoricalTurnsRemainUnreported() {
        var streamed = JSON.createArrayNode();
        var records = new BuilderRunRecords(streamed::add);
        records.accepted(1000);
        records.scopedRuntime(false);
        records.submitted();
        var events = run();
        events.addObject().put("seq", 2).put("type", "span.model_request_start").put("source", "child");
        events.addObject().put("seq", 3).put("type", "span.model_request_end")
                .putObject("payload").put("run_id", "foreign");
        events.addObject().put("seq", 4).put("type", "agent.message")
                .putObject("payload").put("text", "sensitive");
        records.observe("session", "run", events);
        records.reply();
        records.sandboxClosed();
        var turns = JSON.createArrayNode();
        var old = turns.addObject().put("reply", "old");
        var current = turns.addObject();
        records.validated(current);
        assertEquals(1, old.size());
        assertEquals(streamed, current.get("records"));
        assertEquals("1970-01-01T00:00:01Z", streamed.at("/0/at").asText());
        assertEquals(java.util.List.of("accepted", "runtime", "submitted", "reply", "sandbox_closed", "validated"),
                streamed.findValuesAsText("step"));
        assertFalse(current.toString().contains("sensitive"));
    }

    @Test
    void skillContextOnlyReportsCountsAndTheTemporaryPreviewIsNeverRecorded() {
        var streamed = JSON.createArrayNode();
        var records = new BuilderRunRecords(streamed::add);
        var raw = new StringBuilder();
        records.skillPreview(raw::append);
        records.accepted(1000);
        records.context(2, 3);
        records.skillPreview().accept("private");
        records.reply();
        var receipt = JSON.createObjectNode();
        records.validated(receipt);
        var context = streamed.get(1);
        assertEquals(4, context.size());
        assertEquals("context", context.path("step").asText());
        assertTrue(context.path("at").isTextual());
        assertEquals(2, context.path("materials").asInt());
        assertEquals(3, context.path("files").asInt());
        assertEquals("private", raw.toString());
        assertEquals(4, streamed.size());
        assertEquals(streamed, receipt.get("records"));
        assertFalse(receipt.toString().contains("private"));
    }

    @Test
    void orderedFileCallsMatchTheSharedContractAcrossPolls() throws Exception {
        var cases = JSON.readTree(Path.of("../studio-contracts/fixtures/agent-builder-steps.json").toFile());
        ((com.fasterxml.jackson.databind.node.ArrayNode) cases.get("valid")).addAll(
                (com.fasterxml.jackson.databind.node.ArrayNode) cases.get("directory"));
        var events = run();
        var progress = JSON.createArrayNode();
        var records = BuilderRunRecords.forAgent(record -> {
            if (record.path("step").asText().equals("agent")) progress.add(record);
        });
        records.files("builder", JSON.createArrayNode());
        records.scopedRuntime(false);
        for (var expected : cases.path("valid")) {
            String type = switch (expected.path("kind").asText()) {
                case "model_start" -> "span.model_request_start";
                case "model_end" -> "span.model_request_end";
                case "tool_start" -> "tool.call";
                case "tool_end" -> "tool.result";
                default -> throw new AssertionError(expected);
            };
            var event = events.addObject().put("type", type);
            event.set("seq", expected.get("seq"));
            event.set("occurredAt", expected.get("at"));
            var body = event.putObject("payload").put("arguments", "private").put("output", "private");
            if (expected.has("iteration")) body.set("iteration", expected.get("iteration"));
            if (expected.has("tool")) body.set("toolName", expected.get("tool"));
            records.observe("session", "run", events);
        }
        assertEquals(cases.path("valid"), progress);
        var invalid = cases.at("/invalid/2");
        var untrusted = run();
        untrusted.addObject().put("type", "tool.call").put("seq", invalid.path("seq").asText())
                .putObject("payload").set("toolName", invalid.get("tool"));
        var rejected = assertThrows(Failure.class, () -> records.observe("session", "run", untrusted));
        assertEquals("BUILDER_UNEXPECTED_TOOL_ACTIVITY", rejected.getMessage());
        assertEquals(cases.path("valid"), progress);
    }

    @Test
    void agentStepsTrackEveryRootCallOnceAndKeepPrivateDataOutOfTheStream() {
        var progress = JSON.createArrayNode();
        var records = BuilderRunRecords.forAgent(progress::add);
        records.scopedRuntime(false);
        records.submitted();
        records.allowBuiltinSkillRead();
        var events = run();
        events.addObject().put("seq", 2).put("type", "span.model_request_start")
                .put("occurredAt", "2026-12-26T01:02:03Z").putObject("payload")
                .put("iteration", 1).put("prompt", "private");
        records.observe("session", "run", events);
        records.observe("session", "run", events);
        events.addObject().put("seq", 3).put("type", "span.model_request_end");
        events.addObject().put("seq", 4).put("type", "tool.call").putObject("payload")
                .put("toolName", "load_skill_through_path").put("toolCallId", "private");
        events.addObject().put("seq", 5).put("type", "tool.result").putObject("payload")
                .put("toolName", "load_skill_through_path").put("isError", true).put("output", "private");
        events.addObject().put("seq", 6).put("type", "span.model_request_start").putObject("payload")
                .put("iteration", 2);
        events.addObject().put("seq", 7).put("type", "span.model_request_start").put("source", "child");
        events.addObject().put("seq", 8).put("type", "span.model_request_start").put("runId", "foreign");
        events.addObject().put("seq", 9).put("type", "span.model_request_end").putObject("payload")
                .put("status", "succeeded").put("reasoning", "private");
        records.observe("session", "run", events);
        records.observe("session", "run", events);
        records.reply();
        records.sandboxClosed();
        var turn = JSON.createObjectNode();
        records.validated(turn);
        var steps = turn.path("agentSteps");
        assertEquals(List.of("model_start", "model_end", "tool_start", "tool_end", "model_start", "model_end"),
                steps.findValuesAsText("kind"));
        assertEquals("2026-12-26T01:02:03Z", steps.at("/0/at").asText());
        assertEquals("load_skill_through_path", steps.at("/2/tool").asText());
        assertTrue(steps.at("/3/failed").asBoolean());
        assertEquals(2, steps.at("/4/iteration").asInt());
        assertEquals(steps.findValues("kind"), progress.findValues("kind"));
        assertFalse(turn.path("records").toString().contains("model_start"));
        assertFalse(progress.toString().contains("private"));
        assertFalse(turn.toString().contains("private"));
    }

    @Test
    void ignoresRepeatedSpansAndRejectsForeignSessions() {
        var streamed = JSON.createArrayNode();
        var records = new BuilderRunRecords(streamed::add);
        var events = run();
        var marker = events.addObject().put("seq", 2).put("type", "span.model_request_end");
        records.observe("session", "run", events);
        records.observe("session", "run", events);
        assertEquals(1, streamed.size());
        assertEquals("model", streamed.at("/0/step").asText());
        marker.put("sessionId", "other");
        assertEquals("BUILDER_DELIVERY_RESULT_UNKNOWN", assertThrows(Failure.class,
                () -> records.observe("session", "run", events)).getMessage());
        assertThrows(Failure.class, () -> records.validated(JSON.createObjectNode()));
    }

    @Test
    void forbiddenToolActivityDoesNotTurnIntoAnEmptySuccessOrExposeArguments() {
        for (var type : List.of("agent.tool_use", "agent.tool_result")) {
            var streamed = JSON.createArrayNode();
            var records = new BuilderRunRecords(streamed::add);
            var events = run();
            events.addObject().put("seq", 2).put("type", type).putObject("payload")
                    .put("toolName", "private").put("arguments", "private");
            assertEquals("BUILDER_UNEXPECTED_TOOL_ACTIVITY", assertThrows(Failure.class,
                    () -> records.observe("session", "run", events)).getMessage());
            assertTrue(streamed.isEmpty());
        }
    }
}
