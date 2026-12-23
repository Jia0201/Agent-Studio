package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class ManagedStartFailureTest {
    private static final String SESSION = "sess_test";

    private static String id(int n) {
        return "evt_%032x".formatted(n);
    }

    private static ObjectNode receipt(int seq) {
        return JSON.createObjectNode().put("inputEventSeq", String.valueOf(seq)).put("inputEventId", id(seq));
    }

    private static ObjectNode event(ArrayNode events, String type) {
        int seq = events.size() + 1;
        return events.addObject().put("sessionId", SESSION).put("seq", String.valueOf(seq))
                .put("id", id(seq)).put("type", type).putObject("payload");
    }

    private static void failed(ArrayNode events, String code, String status) {
        event(events, "user.message").put("text", "identical input");
        event(events, "session.status_running").put("status", "running");
        event(events, "session.error").putObject("error").put("code", code);
        event(events, "session.status_" + status).put("status", status)
                .putObject("stopReason").putObject("error").put("code", code);
    }

    @Test
    void identifiesOnlyTheAdmittedInputWithoutUsingTextOrAnotherTurnsFailure() {
        var events = JSON.createArrayNode();
        event(events, "user.message").put("text", "identical input");
        event(events, "session.status_running").put("status", "running");
        event(events, "session.run_started").put("run_id", "r");
        event(events, "session.status_idle").put("status", "idle");
        failed(events, "turn_failed", "terminated");
        assertTrue(ManagedStartFailure.matches(SESSION, receipt(5), events));
        assertFalse(ManagedStartFailure.matches(SESSION, receipt(1), events));
        assertFalse(ManagedStartFailure.matches(SESSION, receipt(5).put("inputEventId", id(1)), events));
        assertFalse(ManagedStartFailure.matches(SESSION, receipt(5).put("inputEventSeq", "1"), events));
        assertFalse(ManagedStartFailure.matches(SESSION, receipt(5).without("inputEventId"), events));
    }

    @Test
    void anIdleSessionIsOnlyEvidenceForTheManagedMcpStartError() {
        var events = JSON.createArrayNode();
        failed(events, "mcp_connection_failed_error", "idle");
        failed(events, "turn_failed", "idle");
        failed(events, "unrecognised", "terminated");
        assertTrue(ManagedStartFailure.matches(SESSION, receipt(1), events));
        assertFalse(ManagedStartFailure.matches(SESSION, receipt(5), events));
        assertFalse(ManagedStartFailure.matches(SESSION, receipt(9), events));
    }

    @Test
    void partialAmbiguousOrAssignedEventsRemainUnconfirmed() {
        for (String issue : List.of("gap", "incomplete", "duplicateSeq", "duplicateId", "differentSession",
                "child", "assignedRun", "assignedTurn", "truncated", "conflictingError", "wrongStatus", "runStarted")) {
            var events = JSON.createArrayNode();
            failed(events, "turn_failed", "terminated");
            switch (issue) {
                case "gap" -> ((ObjectNode) events.get(2)).put("seq", "5");
                case "incomplete" -> events.remove(3);
                case "duplicateSeq" -> events.addObject().put("seq", 1).put("id", id(7));
                case "duplicateId" -> events.addObject().put("seq", 8).put("id", id(1));
                case "differentSession" -> ((ObjectNode) events.get(3)).put("sessionId", "foreign");
                case "child" -> ((ObjectNode) events.at("/2/payload")).put("source", "child");
                case "assignedRun" -> ((ObjectNode) events.get(0)).put("runId", "r");
                case "assignedTurn" -> ((ObjectNode) events.at("/2/payload")).put("turn_id", "t");
                case "truncated" -> ((ObjectNode) events.get(1)).put("truncated", true);
                case "conflictingError" -> ((ObjectNode) events.at("/3/payload/stopReason/error")).put("code", "other");
                case "wrongStatus" -> ((ObjectNode) events.at("/3/payload")).put("status", "idle");
                case "runStarted" -> ((ObjectNode) events.get(2)).put("type", "session.run_started");
            }
            assertFalse(ManagedStartFailure.matches(SESSION, receipt(1), events), issue);
        }
    }
}
