package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.List;

/** Managed AgentScope can fail while building the agent, before a Run exists. */
final class ManagedStartFailure {
    private ManagedStartFailure() {}

    private static final List<String> ASSIGNMENTS = List.of(
            "run_id", "runId", "turn_id", "turnId", "source", "member_key", "memberKey",
            "member_instance_id", "memberInstanceId", "parent_session_id", "parentSessionId");

    static boolean matches(String sessionId, JsonNode receipt, JsonNode events) {
        String id = receipt.path("inputEventId").textValue();
        String seq = receipt.path("inputEventSeq").textValue();
        if (sessionId == null || sessionId.isBlank() || id == null || !id.matches("evt_[a-f0-9]{32}")
                || seq == null || !seq.matches("[1-9][0-9]{0,17}") || !events.isArray()) return false;

        // Only the contiguous admission, running, error and stop events from the same
        // turn lease are proof. Never search ahead for the next error or match by text.
        long first = Long.parseLong(seq);
        var chain = new JsonNode[4];
        var ids = new HashSet<String>();
        for (var event : events) {
            String eventId = event.path("id").textValue();
            if (eventId != null && !ids.add(eventId)) return false;
            long offset = LegacyExecutionProjection.sequence(event) - first;
            if (offset < 0 || offset >= chain.length) continue;
            if (chain[(int) offset] != null || eventId == null || !eventId.matches("evt_[a-f0-9]{32}")
                    || !sessionId.equals(event.path("sessionId").textValue())
                    || !event.path("payload").isObject() || !unassigned(event)
                    || !unassigned(event.get("payload"))) return false;
            chain[(int) offset] = event;
        }
        for (var event : chain) if (event == null) return false;
        if (!id.equals(chain[0].path("id").textValue())
                || !"user.message".equals(chain[0].path("type").textValue())
                || !"session.status_running".equals(chain[1].path("type").textValue())
                || !"running".equals(chain[1].at("/payload/status").textValue())
                || !"session.error".equals(chain[2].path("type").textValue())) return false;

        String code = chain[2].at("/payload/error/code").textValue();
        if (code == null || !code.equals(chain[3].at("/payload/stopReason/error/code").textValue())) return false;
        String status = chain[3].at("/payload/status").textValue();
        if (!("session.status_" + status).equals(chain[3].path("type").textValue())) return false;
        return "turn_failed".equals(code) && "terminated".equals(status)
                || "mcp_connection_failed_error".equals(code) && "idle".equals(status);
    }

    private static boolean unassigned(JsonNode node) {
        return !node.has("truncated") && ASSIGNMENTS.stream().noneMatch(node::has);
    }
}
