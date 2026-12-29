package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.commons.logging.ObservationText;

import java.time.Instant;
import java.util.Map;

import static io.agentstudio.platform.persistence.Jdbc.number;
import static io.agentstudio.platform.persistence.Jdbc.text;

/** The stored turns and OTLP export share one logical conversation and the gateway's actual run IDs. */
public final class BuilderObservation {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BuilderObservation.class);
    private static final String[] STEP_FIELDS = {"step", "seq", "kind", "at", "iteration", "tool", "failed"};

    private BuilderObservation() {}

    static ObjectNode summary(WorkspacePrincipal owner, Map<String, Object> row) {
        String id = text(row, "session_id");
        String run = row.get("last_run") == null ? null : text(row, "last_run");
        var updated = text(row, "created_at");
        var item = JSON.createObjectNode().put("agentId", BuiltinAgent.AGENT.runtimeId())
                .put("sessionId", id).put("title", ObservationText.title(text(row, "title"), 60, "新建 Agent"))
                .put("lastRunId", run)
                .put("updatedAt", updated).put("createdAt", Instant.ofEpochMilli(number(row, "started_at")).toString())
                .put("canDelete", false).put("deleteBlockedReason", "BUILDER_SESSION_READ_ONLY");
        if (run == null) return item.putNull("traceId");
        return item.put("traceId", OfficialRunExport.traceId(owner, id, run));
    }

    public static ObjectNode debug(WorkspacePrincipal owner, String session, JsonNode turns) {
        var result = JSON.createObjectNode().put("id", session);
        var items = result.putArray("turns");
        for (var turn : turns) {
            if (!turn.path("runId").isTextual()) continue;
            var copy = JSON.createObjectNode();
            for (String field : new String[] {"input", "reply", "runId", "runtimeSessionId", "state"}) {
                if (!turn.path(field).isTextual()) continue;
                String value = turn.get(field).asText();
                copy.put(field, field.equals("input") || field.equals("reply")
                        ? ObservationText.filter(value) : ObservationText.metadata(value));
            }
            if (turn.path("summary").isArray()) {
                var summary = copy.putArray("summary");
                for (var line : turn.path("summary")) {
                    if (line.isTextual()) summary.add(ObservationText.filter(line.asText()));
                }
            }
            steps(turn, copy, "records", "step", "at");
            steps(turn, copy, "agentSteps", STEP_FIELDS);
            copy.put("traceId", OfficialRunExport.traceId(owner, session, turn.get("runId").asText()));
            items.add(copy);
        }
        return result;
    }

    /** The trace fallback uses the same allowlist and redaction as personal Debug. */
    public static ObjectNode debugSteps(WorkspacePrincipal owner, String session, JsonNode turn) {
        String runId = turn.required("runId").asText();
        var result = JSON.createObjectNode().put("id", session).put("runId", runId)
                .put("traceId", OfficialRunExport.traceId(owner, session, runId));
        steps(turn, result, "agentSteps", STEP_FIELDS);
        return result;
    }

    private static void steps(JsonNode turn, ObjectNode out, String key, String... fields) {
        if (!turn.path(key).isArray()) return;
        var steps = out.putArray(key);
        for (var step : turn.get(key)) {
            var item = steps.addObject();
            for (String field : fields) {
                var value = step.path(field);
                if (value.isTextual()) item.put(field, ObservationText.metadata(value.asText()));
                else if (value.isBoolean() || value.isIntegralNumber()) item.set(field, value);
            }
        }
    }

    static void publish(ExecutionLinks links, WorkspacePrincipal owner, BuiltinAgent identity, String session,
            JsonNode chat, JsonNode window, String reply) {
        var exporter = links.observations();
        if (exporter == null) return;
        try {
            var link = JSON.createObjectNode().put("id", session).put("agentId", identity.runtimeId()).put("agentName", identity.displayName())
                .put("configurationRevision", 1).put("engine", chat.path("engine").asText())
                .put("officialSessionId", chat.path("sessionId").asText())
                .put("officialRuntimeSessionId", chat.path("runtimeSessionId").asText());
            exporter.observe(owner, link, projection(window, reply), reply != null);
        } catch (RuntimeException unavailable) {
            // Observation is best-effort and cannot roll back a committed builder operation.
            LOG.warn("builder_observation_unavailable");
        }
    }

    // Retain correlation and ambiguity markers, never raw proposals or private tool data.
    static JsonNode projection(JsonNode window, String reply) {
        var safe = JSON.createArrayNode();
        for (var event : window) {
            var type = LegacyExecutionProjection.type(event);
            if ("agent.output.delta".equals(type)) {
                safe.addObject().put("type", type).set("seq", event.get("seq"));
                continue;
            }
            var copy = JSON.createObjectNode().put("type", type);
            var payload = copy.putObject("payload");
            for (String key : java.util.List.of("seq", "runId", "run_id", "turnId", "turn_id", "reply_id", "sessionId",
                    "session_id", "status", "attempt_id", "engine", "runtime", "isolation", "occurredAt", "occurred_at",
                    "request_id", "span_id", "parent_span_id", "iteration", "purpose", "isError", "is_error",
                    "toolName", "tool_name", "tool_call_name", "toolCallId", "tool_call_id", "member_key", "memberKey", "member_instance_id", "memberInstanceId",
                    "source", "parent_session_id", "parentSessionId", "truncated")) {
                if (event.has(key)) copy.set(key, event.get(key));
                if (event.path("payload").has(key)) payload.set(key, event.get("payload").get(key));
            }
            if (reply != null) {
                if ("user.message".equals(type)) payload.set("text", event.at("/payload/text"));
                if ("agent.message".equals(type)) payload.put("text", reply);
            }
            safe.add(copy);
        }
        return safe;
    }
}
