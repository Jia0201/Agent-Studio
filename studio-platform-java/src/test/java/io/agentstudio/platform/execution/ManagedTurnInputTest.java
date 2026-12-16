package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;

class ManagedTurnInputTest {
    private static ObjectNode add(ArrayNode events, int seq, String type) {
        return events.addObject()
                .put("id", "event-" + seq)
                .put("seq", String.valueOf(seq))
                .put("type", type)
                .putObject("payload");
    }

    private static ArrayNode managed() {
        var events = JSON.createArrayNode();
        add(events, 1, "user.message").put("text", "same question");
        add(events, 2, "session.status_running").put("status", "running");
        add(events, 3, "session.run_started").put("run_id", "run-a");
        return events;
    }

    private static ArrayNode runs(ArrayNode events) {
        return LegacyExecutionProjection.runs(
                JSON.createObjectNode(), JSON.createObjectNode(), events);
    }

    private static void noReceipt(JsonNode run) {
        assertFalse(run.has("inputEventId"));
        assertFalse(run.has("inputEventSeq"));
    }

    @Test
    void fileMetadataRequiresMatchingExecutionModeAndSession() {
        for (var mode : java.util.List.of("execution", "session")) {
            String sessionId = (mode.equals("execution") ? "exec_" : "sbx_") + "1".repeat(32);
            var link = JSON.createObjectNode().put("officialSessionId", sessionId)
                    .put("officialRuntimeSessionId", sessionId);
            var events = managed();
            ((ObjectNode) events.at("/0/payload")).put("isolation", mode)
                    .putArray("attachments").addObject().put("name", "test.txt");
            add(events, 4, "agent.message").put("run_id", "run-a").put("isolation", mode)
                    .putArray("generatedFiles").addObject().put("name", "out.txt");
            var run = LegacyExecutionProjection.runs(link, JSON.createObjectNode(), events).get(0);
            assertEquals("test.txt", run.at("/attachments/0/name").textValue());
            assertEquals("out.txt", run.at("/generatedFiles/0/name").textValue());
            link.put("officialSessionId", "other");
            var refused = LegacyExecutionProjection.runs(link, JSON.createObjectNode(), events).get(0);
            assertFalse(refused.has("attachments"));
            assertFalse(refused.has("generatedFiles"));
        }
    }

    @Test
    void managedAdmissionsBindTheExactPersistedEventAcrossRepeatedMessages() {
        var events = managed();
        add(events, 4, "session.status_idle");
        add(events, 5, "user.message").put("text", "same question");
        add(events, 7, "session.run_started").put("run_id", "run-b");
        add(events, 6, "session.status_running").put("status", "running");
        var runs = runs(events);
        assertEquals("same question", runs.at("/0/input").asText());
        assertEquals("captured", runs.at("/0/capture/input").asText());
        assertEquals("event-1", runs.at("/0/inputEventId").asText());
        assertEquals("1", runs.at("/0/inputEventSeq").textValue());
        assertEquals("event-5", runs.at("/1/inputEventId").asText());
        assertEquals("5", runs.at("/1/inputEventSeq").textValue());
        assertSame(events.get(4), LegacyExecutionProjection.inputEvent(events, events.get(5)));
        ((ObjectNode) events.get(0)).remove("id");
        var run = runs(events).get(0);
        assertFalse(run.has("inputEventId"));
        assertEquals("1", run.path("inputEventSeq").textValue());
    }

    @Test
    void gapsConflictAndForeignOrChildEventsRemainUnknown() {
        for (String issue :
                new String[] {
                    "gap",
                    "wrongStatus",
                    "foreignRun",
                    "foreignSession",
                    "child",
                    "duplicateSequence",
                    "duplicateId",
                    "duplicateRun",
                    "oldTurn"
                }) {
            var events = managed();
            switch (issue) {
                case "gap" -> ((ObjectNode) events.get(2)).put("seq", 5);
                case "wrongStatus" -> ((ObjectNode) events.at("/1/payload")).put("status", "idle");
                case "foreignRun" -> ((ObjectNode) events.at("/0/payload")).put("run_id", "other");
                case "foreignSession" -> {
                    ((ObjectNode) events.get(0)).put("sessionId", "other");
                    ((ObjectNode) events.get(2)).put("sessionId", "this");
                }
                case "child" -> ((ObjectNode) events.get(0)).put("source", "child");
                case "duplicateSequence" -> events.add(events.get(0).deepCopy());
                case "duplicateId" -> events.addObject().put("id", "event-1").put("seq", 4);
                case "duplicateRun" -> add(events, 4, "session.run_started").put("run_id", "run-a");
                case "oldTurn" -> ((ObjectNode) events.get(1)).put("type", "session.status_idle");
            }
            var run = runs(events).get(0);
            assertEquals("not_captured", run.at("/capture/input").asText(), issue);
            noReceipt(run);
            assertNull(LegacyExecutionProjection.inputEvent(events, events.get(2)), issue);
        }
    }

    @Test
    void legacyAdjacencyIsOnlyForDisplayAndExplicitConflictsAreRejected() {
        var events = JSON.createArrayNode();
        var start = add(events, 1, "session.run_started").put("run_id", "r").put("turn_id", "t");
        var input = add(events, 2, "user.message").put("text", "question");
        assertEquals("question", runs(events).at("/0/input").asText());
        noReceipt(runs(events).get(0));
        assertNull(LegacyExecutionProjection.inputEvent(events, events.get(0)));
        input.put("turn_id", "t");
        assertEquals("event-2", runs(events).at("/0/inputEventId").asText());
        input.put("run_id", "other");
        assertEquals("not_captured", runs(events).at("/0/capture/input").asText());
        noReceipt(runs(events).get(0));
        input.remove("run_id");
        add(events, 3, "session.run_started")
                .put("run_id", "r2")
                .put("turn_id", start.path("turn_id").asText());
        noReceipt(runs(events).get(0));
        noReceipt(runs(events).get(1));
    }
}
