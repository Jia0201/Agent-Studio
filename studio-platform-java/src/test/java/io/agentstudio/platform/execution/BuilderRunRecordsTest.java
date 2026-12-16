package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;

import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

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
        records.catalog(JSON.createObjectNode().put("model1", "sensitive").put("skill2", "sensitive")
                .put("skill3", "sensitive").put("mcp4", "sensitive").put("memory5", "sensitive"));
        records.runtime();
        records.submitted();
        var events = run();
        events.addObject().put("seq", 2).put("type", "span.model_request_start").put("source", "child");
        events.addObject().put("seq", 3).put("type", "span.model_request_end")
                .putObject("payload").put("run_id", "foreign");
        events.addObject().put("seq", 4).put("type", "agent.message")
                .putObject("payload").put("text", "sensitive");
        records.observe("session", "run", events);
        records.reply();
        var turns = JSON.createArrayNode();
        var old = turns.addObject().put("reply", "old");
        var current = turns.addObject();
        records.validated(current);
        assertEquals(1, old.size());
        assertEquals(streamed, current.get("records"));
        assertEquals("1970-01-01T00:00:01Z", streamed.at("/0/at").asText());
        assertEquals(1, streamed.at("/1/models").asInt());
        assertEquals(2, streamed.at("/1/skills").asInt());
        assertEquals(1, streamed.at("/1/mcp").asInt());
        assertEquals(1, streamed.at("/1/memory").asInt());
        assertEquals(6, streamed.size());
        assertEquals("reply", streamed.at("/4/step").asText());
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
