package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.List;
import java.util.Set;

/** Projects raw official/runtime events and reply previews into workbench event envelopes. */
final class ExecutionEventProjector {
    private ExecutionEventProjector() {}

    static boolean rootModel(JsonNode link, String runId, JsonNode event) {
        var payload = event.path("payload");
        if (!"managed".equals(link.path("runner").textValue())
                || !ExecutionLinks.isAgentScopeEngine(link.path("engine").textValue())
                || !event.path("sessionId").isTextual() || event.get("sessionId").asText().isBlank()
                || !event.path("sessionId").equals(link.path("officialRuntimeSessionId"))
                || !runId.equals(payload.path("run_id").textValue())
                || !payload.path("reply_id").isTextual() || payload.get("reply_id").asText().isBlank())
            return false;
        return unambiguousRoot(event);
    }

    static boolean unambiguousRoot(JsonNode event) {
        for (var node : List.of(event, event.path("payload"))) {
            if (node.has("truncated") && !BooleanNode.FALSE.equals(node.get("truncated"))) return false;
            for (String key : List.of("source", "member_key", "memberKey", "member_instance_id",
                    "memberInstanceId", "parent_session_id", "parentSessionId"))
                if (node.has(key)) return false;
        }
        return true;
    }

    static JsonNode replyPreview(JsonNode link, String runId, JsonNode selected, JsonNode preview) {
        if (preview == null || !preview.isObject() || preview.size() != 5
                || !runId.equals(preview.path("runId").textValue())
                || !preview.path("sessionId").equals(link.path("officialRuntimeSessionId"))
                || !preview.path("eventId").asText("").matches("evt_[0-9a-f]{32}")
                || !preview.path("text").isTextual() || preview.get("text").asText().isBlank()
                || preview.get("text").asText().length() > 65_536) return null;
        JsonNode open = null;
        for (var item : selected) {
            if (!LegacyExecutionProjection.root(item)) continue;
            switch (LegacyExecutionProjection.type(item)) {
                case "span.model_request_start" -> open = item;
                case "span.model_request_end", "span.agent.end", "agent.message",
                        "agent.tool_use", "agent.tool_result", "session.status_idle",
                        "session.error", "session.interrupted", "session.status_terminated" -> open = null;
                default -> { }
            }
        }
        if (open == null || !rootModel(link, runId, open)
                || !preview.path("replyId").equals(open.at("/payload/reply_id"))) return null;
        return ConfigurationStore.JSON.createObjectNode().put("runId", runId)
                .put("replyId", preview.get("replyId").textValue())
                .put("eventId", preview.get("eventId").textValue())
                .put("text", preview.get("text").textValue());
    }

    private static void projectToolReply(JsonNode link, String runId, JsonNode event, ObjectNode payload) {
        if (!"span.model_request_end".equals(event.path("type").textValue())
                || !rootModel(link, runId, event)) return;
        var response = payload.path("response");
        var blocks = response.path("blocks");
        if (!"sdk-response-deltas".equals(response.path("captureKind").textValue())
                || !BooleanNode.FALSE.equals(response.get("truncated"))
                || response.size() != 3 || !blocks.isArray()) return;
        var text = new StringBuilder();
        boolean tool = false;
        for (var block : blocks) {
            String delta = block.path("delta").textValue();
            if (delta == null || delta.length() > 65_536) return;
            switch (block.path("type").asText()) {
                case "text", "reasoning" -> {
                    if (block.size() != 3 || !block.path("block_id").isTextual()
                            || block.get("block_id").asText().isBlank()) return;
                    if (!tool && "text".equals(block.get("type").textValue())) {
                        if (text.length() + delta.length() > 65_536) return;
                        text.append(delta);
                    }
                }
                case "tool_call" -> {
                    if (block.size() != 4 || !block.path("tool_call_id").isTextual()
                            || block.get("tool_call_id").asText().isBlank()
                            || !block.path("name").isTextual() || block.get("name").asText().isBlank()) return;
                    tool = true;
                }
                default -> { return; }
            }
        }
        if (tool && !text.toString().isBlank()) payload.put("studioReply", text.toString());
    }

    private static boolean rootReplyDelta(String runId, JsonNode event) {
        var body = event.path("payload");
        return unambiguousRoot(event) && runId.equals(event.path("run_id").textValue())
                && runId.equals(event.path("runId").textValue())
                && runId.equals(body.path("run_id").textValue())
                && body.path("reply_id").isTextual() && !body.path("reply_id").asText().isBlank()
                && body.path("reply_id").equals(event.path("reply_id"))
                && body.path("delta").isTextual();
    }

    static JsonNode experienceDelta(String runId, JsonNode event) {
        if (!rootReplyDelta(runId, event)) return null;
        var body = event.get("payload");
        var delta = body.get("delta").textValue();
        var reply = body.get("reply_id").textValue();
        String time = LegacyExecutionProjection.time(event);
        String eventId = event.path("id").textValue();
        if (time == null || eventId == null || eventId.isBlank() || eventId.length() > 128
                || reply.length() > 128 || delta.isEmpty() || delta.length() > 65_536) return null;
        var result = ConfigurationStore.JSON.createObjectNode().put("schemaVersion", "agent-event/0.1.0")
                .put("eventId", eventId).put("eventType", "agent.output.delta")
                .put("runId", runId).put("eventSequence", event.get("seq").asText()).put("occurredAt", time);
        result.putObject("payload").put("reply_id", reply).put("delta", delta);
        return result;
    }

    static JsonNode projectEvent(JsonNode link, String runId, JsonNode event, JsonNode policy, boolean replyAllowed) {
        String timestamp = LegacyExecutionProjection.time(event);
        if (timestamp == null) return null;
        if ("agent.output.delta".equals(LegacyExecutionProjection.type(event))
                && SessionMode.anyScopedId(link.path("officialRuntimeSessionId").textValue())) {
            if (!replyAllowed || !rootReplyDelta(runId, event)) return null;
            ObjectNode safe = event.deepCopy();
            safe.retain("id", "seq", "type", "run_id", "runId", "reply_id", "createdAt", "occurredAt", "payload");
            ((ObjectNode) safe.get("payload")).retain("run_id", "reply_id", "delta");
            event = safe;
        }
        String rawType = LegacyExecutionProjection.type(event),
                mapped =
                        switch (rawType) {
                            case "session.run_started" -> "run.started";
                            case "session.error" -> "run.failed";
                            case "agent.message", "agent.child_message" -> "agent.output.completed";
                            case "span.agent.start" -> "agent.instance.started";
                            case "span.agent.end" -> "agent.instance.completed";
                            case "agent.tool_use" -> "tool.operation.arguments_ready";
                            case "agent.tool_result" ->
                                    LegacyExecutionProjection.toolResultType(event.path("payload").path("state").asText());
                            case "span.model_request_start" -> "model.call.started";
                            case "span.model_request_end" -> "model.call.completed";
                            default -> rawType;
                        };
        var result =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("schemaVersion", "agent-event/0.1.0")
                        .put("eventId", event.path("id").asText())
                        .put("eventType", mapped)
                        .put("runId", runId)
                        .put("sourceId", link.path("engine").asText())
                        .put("sourceEventId", event.path("id").asText())
                        .put("sourceSeq", event.path("seq").asText())
                        .put("eventSequence", event.path("seq").asText())
                        .put("occurredAt", timestamp)
                        .put("completeness", "partial");
        var payload =
                event.path("payload").isObject()
                        ? (ObjectNode) event.path("payload").deepCopy()
                        : ConfigurationStore.JSON.createObjectNode();
        payload.remove("studioProgress");
        if (payload.remove("studioReply") != null || event.has("studioReply")) {
            ObjectNode safe = event.deepCopy();
            safe.remove("studioReply");
            safe.set("payload", payload.deepCopy());
            event = safe;
        }
        if (ToolConfirmations.isConfirmation(event)) {
            var ticket = (ObjectNode) ToolConfirmations.details(event).deepCopy();
            ticket.retain("kind", "approvalId", "toolUseId", "toolName", "expiresAt", "requestedAt",
                    "inputSha256", "allow", "status", "decisionVersion");
            if (payload.has("stopReason")) {
                payload.retain("status");
                payload.set("stopReason", ticket);
            } else payload = ticket;
            ObjectNode safe = event.deepCopy();
            safe.set("payload", payload.deepCopy());
            event = safe;
        }
        // Keep a single copy of private details, outside frameworkEvent/officialEvent.
        JsonNode details = payload.remove("debugDetails");
        if (details != null) {
            ObjectNode original = event.deepCopy();
            original.set("payload", payload.deepCopy());
            event = original;
        }
        var framework = payload.deepCopy();
        if (details != null && details.isObject()) payload.set("debugDetails", details);
        PlanProgress.project(policy, event, payload);
        if (replyAllowed) projectToolReply(link, runId, event, payload);
        LegacyExecutionProjection.copyText(framework, payload, "memberKey", "member_key", "memberKey");
        LegacyExecutionProjection.copyText(framework, payload, "memberInstanceId", "member_instance_id", "memberInstanceId");
        LegacyExecutionProjection.copyText(framework, payload, "attemptId", "attempt_id", "attemptId");
        LegacyExecutionProjection.copyText(framework, payload, "turnId", "turn_id", "turnId");
        LegacyExecutionProjection.copyText(
                framework, payload, "callId", "call_id", "callId", "toolCallId", "tool_call_id", "tool_use_id");
        LegacyExecutionProjection.copyText(framework, payload, "parentCallId", "parent_call_id", "parentCallId");
        LegacyExecutionProjection.copyText(framework, payload, "parentSessionId", "parent_session_id", "parentSessionId");
        LegacyExecutionProjection.copyText(framework, framework, "tool_call_id", "tool_call_id", "toolCallId", "tool_use_id");
        LegacyExecutionProjection.copyText(framework, framework, "tool_call_name", "tool_call_name", "toolName", "name");
        String instance = payload.path("memberInstanceId").asText();
        if (LegacyExecutionProjection.uuid(instance)) result.put("instanceId", instance);
        String span = framework.path("span_id").asText(framework.path("spanId").asText(payload.path("callId").asText()));
        if (LegacyExecutionProjection.uuid(span)) result.put("spanId", span);
        String parent = framework.path("parent_span_id")
                .asText(framework.path("parentSpanId").asText(payload.path("parentCallId").asText()));
        if (LegacyExecutionProjection.uuid(parent)) result.put("parentSpanId", parent);
        var capture =
                payload.putObject("capture")
                        .put("member", payload.has("memberKey") ? "captured" : "not_captured")
                        .put("attempt", payload.has("attemptId") ? "captured" : "not_captured")
                        .put("call", payload.has("callId") || result.has("spanId") ? "captured" : "not_captured")
                        .put("parent", payload.has("parentCallId") || result.has("parentSpanId") ? "captured" : "not_captured");
        capture.put("timing", LegacyExecutionProjection.occurred(event) == null ? "recorded_only" : "captured");
        if (rawType.equals("agent.tool_use")) capture.put("executionStart", "not_captured");
        payload.set("frameworkEvent", framework);
        payload.set("officialEvent", event);
        payload.put("officialSessionId", link.path("officialSessionId").asText());
        if (Set.of("agent.message", "agent.child_message").contains(rawType)
                && payload.path("text").isTextual())
            payload.put("output", payload.path("text").asText());
        result.set("payload", payload);
        return result;
    }
}
