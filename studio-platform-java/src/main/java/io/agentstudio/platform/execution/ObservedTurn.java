package io.agentstudio.platform.execution;

import static io.agentstudio.platform.execution.LegacyExecutionProjection.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.List;
import java.util.regex.Pattern;

/** Select just the public text of one proven debug turn, before queuing anything for export. */
final class ObservedTurn {
    private static final int PREVIEW_LIMIT = 16_000;
    private static final int MAX_TEXT = 1_048_576;
    private static final Pattern PRIVATE_BLOCK = Pattern.compile(
            "(?i)</?(?:think|thinking|reasoning|analysis|tool_call|tool_result)\\b");
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)-----BEGIN [^\\n]*PRIVATE KEY-----|(?:authorization|cookie|(?:api|access|private)[-_. ]?key"
                    + "|password|passwd|secret|token|密钥|密码|口令|令牌|验证码|[?&]key)[\\s\"']*(?:[:=：]|为|是|is\\b)"
                    + "|(?:bearer|basic)\\s+\\S+"
                    + "|(?<![A-Za-z0-9])(?:sk-|asv2_|AIza|gh[pousr]_|github_pat_|AKIA|xox[baprs]-)[A-Za-z0-9_.-]{8,}"
                    + "|eyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+|://[^/\\s?#@]+@");
    private static final Pattern PII = Pattern.compile(
            "(?i)(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"
                    + "|(?<!\\d)(?:\\d[ -]?){12,18}\\d[Xx]?(?!\\d)"
                    + "|(?<!\\d)(?:\\+?86[ -]?)?1[3-9]\\d[ -]?\\d{4}[ -]?\\d{4}(?!\\d)");

    private ObservedTurn() {}

    static ObjectNode preview(JsonNode link, List<JsonNode> events, JsonNode start, JsonNode end,
            boolean gateway, boolean succeeded) {
        var result = ConfigurationStore.JSON.createObjectNode();
        if (!bound(link, start, start, gateway) || !bound(link, start, end, gateway)) return result;
        // Debug has display-only adjacency fallbacks. Only its unambiguous receipt is exportable.
        var input = inputEvent(events, start);
        if (input != null && sequence(input) >= sequence(start) - 2 && sequence(input) < sequence(end)
                && bound(link, start, input, gateway))
            put(result, "query", input.at("/payload/text").textValue());
        if (succeeded) put(result, "reply", reply(link, events, start, end, gateway));
        return result;
    }

    private static boolean bound(JsonNode link, JsonNode start, JsonNode item, boolean gateway) {
        if (!root(item)) return false;
        String run = start.at("/payload/run_id").asText();
        String turn = start.at("/payload/turn_id").textValue();
        for (var node : List.of(item, item.path("payload"))) {
            if (node.has("truncated") && !BooleanNode.FALSE.equals(node.get("truncated"))) return false;
            for (String key : List.of("source", "member_key", "memberKey", "member_instance_id",
                    "memberInstanceId", "parent_session_id", "parentSessionId", "tool_call_id", "toolCallId"))
                if (node.hasNonNull(key)) return false;
            for (String key : List.of("sessionId", "session_id"))
                if (node.hasNonNull(key) && !node.get(key).equals(link.path("officialRuntimeSessionId")))
                    return false;
            for (String key : List.of("runId", "run_id"))
                if (node.hasNonNull(key) && !run.equals(node.get(key).textValue())) return false;
            for (String key : List.of("turnId", "turn_id"))
                if (node.hasNonNull(key) && (turn == null || !turn.equals(node.get(key).textValue()))) return false;
        }
        if (item.hasNonNull("reply_id") && item.path("payload").hasNonNull("reply_id")
                && !item.path("reply_id").equals(item.at("/payload/reply_id"))) return false;
        if (!gateway) return true;
        for (String key : List.of("engine", "runtime", "isolation", "run_id"))
            if (!item.path("payload").path(key).equals(start.path("payload").path(key))) return false;
        return run.equals(item.path("run_id").textValue()) && run.equals(item.path("runId").textValue());
    }

    private static String reply(JsonNode link, List<JsonNode> events, JsonNode start, JsonNode end,
            boolean gateway) {
        StringBuilder stream = new StringBuilder();
        String replyId = null;
        boolean complete = true;
        String answer = null;
        for (var item : events) {
            if (sequence(item) <= sequence(start)) continue;
            if (sequence(item) >= sequence(end)) break;
            if (!root(item)) continue;
            var body = item.path("payload");
            switch (type(item)) {
                case "agent.message" -> {
                    // The persisted final answer supersedes any live fragments, even if blank.
                    complete = false;
                    answer = bound(link, start, item, gateway) ? body.path("text").textValue() : null;
                }
                case "agent.output.delta" -> {
                    // Only the gateway guarantees these are public text deltas. Never inspect
                    // model spans, tool arguments/results or reasoning to reconstruct an answer.
                    var id = body.path("reply_id").textValue();
                    var delta = body.path("delta").textValue();
                    // Only runtime, engine, isolation, run_id, reply_id and delta may be present.
                    if (!complete || !gateway || body.size() != 6 || !bound(link, start, item, true)
                            || id == null || id.isBlank() || !id.equals(item.path("reply_id").textValue())
                            || replyId != null && !replyId.equals(id)
                            || delta == null || delta.length() > MAX_TEXT - stream.length()) {
                        complete = false;
                    } else {
                        replyId = id;
                        stream.append(delta);
                    }
                }
                case "tool.call", "tool.result", "agent.tool_use", "agent.tool_result",
                        "session.requires_action", "session.status_requires_action" -> {
                    complete = false;
                    answer = null;
                }
                default -> {}
            }
        }
        return complete ? stream.toString() : answer;
    }

    private static void put(ObjectNode result, String field, String text) {
        if (text == null || text.isBlank() || text.length() > MAX_TEXT || PRIVATE_BLOCK.matcher(text).find()) return;
        // Combine fragments first. Mask full matches before applying a UTF-16-safe excerpt limit.
        String safe = CREDENTIAL.matcher(text).find() ? "[REDACTED]" : PII.matcher(text).replaceAll("[REDACTED]");
        if (safe.length() > PREVIEW_LIMIT) {
            int cut = PREVIEW_LIMIT - 1;
            if (Character.isHighSurrogate(safe.charAt(cut - 1))) cut--;
            safe = safe.substring(0, cut) + "…";
        }
        result.put(field, safe);
    }
}
