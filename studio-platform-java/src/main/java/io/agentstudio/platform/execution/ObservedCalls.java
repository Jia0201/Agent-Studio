package io.agentstudio.platform.execution;

import static io.agentstudio.platform.execution.LegacyExecutionProjection.occurred;
import static io.agentstudio.platform.execution.LegacyExecutionProjection.sequence;
import static io.agentstudio.platform.execution.LegacyExecutionProjection.type;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Only paired lifecycle metadata belongs to workspace observation. Private Debug fields stay private. */
final class ObservedCalls {
    private ObservedCalls() {}

    private record Key(String kind, String owner, String id) {}
    private record Open(Key key, JsonNode event, String parent, String member, String name, long time) {}
    private record Closed(long end, String status) {}

    static void append(ArrayNode spans, JsonNode link, JsonNode start, JsonNode end, List<JsonNode> events) {
        var root = spans.get(0);
        Map<Key, Open> opened = new LinkedHashMap<>();
        Map<Key, Closed> closed = new HashMap<>();
        Set<Key> ambiguous = new HashSet<>();
        for (JsonNode event : events) {
            if (sequence(event) <= sequence(start)) continue;
            if (sequence(event) >= sequence(end)) break;
            String type = type(event);
            String kind = switch (type) {
                case "span.agent.start", "span.agent.end" -> "agent";
                case "span.model_request_start", "span.model_request_end" -> "llm";
                case "tool.call", "tool.result", "span.tool_execution_start", "span.tool_execution_end" -> "tool";
                default -> null;
            };
            if (kind == null || !bound(link, start, event)) continue;
            JsonNode p = event.path("payload");
            String owner = field(p, "member_instance_id", "memberInstanceId");
            String member = field(p, "member_key", "memberKey");
            String parent = field(p, "parent_span_id", "parentSpanId");
            String name = field(p, "toolName", "tool_name", "tool_call_name");
            String id = switch (kind) {
                case "agent" -> owner != null ? owner : field(p, "span_id", "spanId");
                case "llm" -> field(p, "request_id", "span_id");
                default -> field(p, "toolCallId", "tool_call_id", "tool_use_id", "span_id");
            };
            if (id == null || id.length() > 256) continue;
            if (!kind.equals("agent")) {
                if (owner != null && parent != null && !owner.equals(parent)) continue;
                if (parent == null) parent = owner;
                if (parent == null && (member != null || !LegacyExecutionProjection.root(event))) continue;
            }
            Key key = new Key(kind, kind.equals("agent") ? null : parent, id);
            String at = occurred(event);
            if (at == null) continue;
            long time = Instant.parse(at).toEpochMilli();
            if (time < root.path("start_time_ms").asLong() || time > root.path("end_time_ms").asLong()) continue;
            if (type.endsWith("start") || type.equals("tool.call")) {
                if (opened.putIfAbsent(key, new Open(key, event, parent, member, name, time)) != null) ambiguous.add(key);
            } else {
                Open call = opened.get(key);
                if (call == null || time < call.time || !Objects.equals(parent, call.parent)
                        || !Objects.equals(member, call.member) || (name != null && !name.equals(call.name))
                        || closed.putIfAbsent(key, new Closed(time, status(p))) != null) ambiguous.add(key);
            }
        }
        // Parents start before descendants, but normally finish after them.
        Map<String, ObjectNode> members = new HashMap<>();
        for (Open call : opened.values()) {
            Closed result = closed.get(call.key);
            if (result == null || ambiguous.contains(call.key)) continue;
            JsonNode parent = call.parent == null ? root : members.get(call.parent);
            if (parent == null || call.time < parent.path("start_time_ms").asLong()
                    || result.end > parent.path("end_time_ms").asLong()) continue;
            if (spans.size() >= 500) break;
            String spanId = ContentDigests.sha256((root.path("trace_id").asText() + ":" + sequence(call.event))
                    .getBytes(StandardCharsets.UTF_8)).substring(0, 16);
            ObjectNode span = ConfigurationStore.JSON.createObjectNode();
            for (String field : List.of("trace_id", "session_id", "run_id", "service_name")) span.set(field, root.get(field));
            span.put("span_id", spanId).put("parent_span_id", parent.path("span_id").asText())
                    .put("kind", call.key.kind).put("status", result.status)
                    .put("start_time_ms", call.time).put("end_time_ms", result.end);
            var payload = call.event.path("payload");
            switch (call.key.kind) {
                case "agent" -> {
                    span.put("name", "委派 · " + label(call.member, "子智能体"));
                    members.put(call.key.id, span);
                }
                case "tool" -> {
                    String tool = label(call.name, "工具调用");
                    span.put("name", tool).put("tool_name", tool);
                }
                default -> {
                    String title = switch (payload.path("purpose").asText()) {
                        case "plan" -> "制定计划";
                        case "route" -> "选择智能体";
                        case "action" -> "动作决策";
                        case "aggregate" -> "汇总回复";
                        case "context_compaction" -> "压缩上下文";
                        default -> "模型调用";
                    };
                    int iteration = payload.path("iteration").asInt();
                    span.put("name", iteration > 0 ? "ReAct " + iteration + " · " + title : title);
                    String model = label(field(payload, "model", "model_name"), null);
                    if (model != null) span.put("model", model);
                }
            }
            spans.add(span);
        }
    }

    private static boolean bound(JsonNode link, JsonNode start, JsonNode event) {
        var expected = start.path("payload");
        var p = event.path("payload");
        if (!expected.path("run_id").equals(p.path("run_id"))) return false;
        for (var node : List.of(event, p)) {
            if (node.has("truncated") && !node.path("truncated").isBoolean() || node.path("truncated").asBoolean())
                return false;
            for (String field : List.of("turnId", "turn_id"))
                if (node.hasNonNull(field) && expected.hasNonNull("turn_id")
                        && !node.get(field).equals(expected.get("turn_id"))) return false;
            for (String field : List.of("runId", "run_id"))
                if (node.hasNonNull(field) && !node.get(field).equals(expected.get("run_id"))) return false;
            for (String field : List.of("sessionId", "session_id"))
                if (node.hasNonNull(field) && !node.get(field).equals(link.get("officialRuntimeSessionId"))) return false;
        }
        for (String field : List.of("runtime", "engine", "isolation"))
            if (p.hasNonNull(field) && !p.get(field).equals(expected.get(field))) return false;
        return true;
    }

    private static String field(JsonNode node, String... keys) {
        for (String key : keys) if (node.path(key).isTextual() && !node.get(key).textValue().isBlank())
            return node.get(key).textValue();
        return null;
    }

    private static String label(String value, String fallback) {
        return value != null && value.matches("[\\p{L}0-9_./:@-]{1,128}") ? value : fallback;
    }

    private static String status(JsonNode p) {
        if (p.path("isError").asBoolean() || p.path("is_error").asBoolean()) return "error";
        return switch (p.path("status").asText()) {
            case "failed", "error" -> "error";
            case "ok", "completed", "succeeded", "success" -> "ok";
            default -> p.has("isError") || p.has("is_error") ? "ok" : "unset";
        };
    }
}
