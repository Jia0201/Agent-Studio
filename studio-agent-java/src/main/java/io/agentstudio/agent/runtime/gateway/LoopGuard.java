package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** One turn only. Never store tool payloads, authorize tools or drive the native SDK loop here. */
final class LoopGuard {
    enum Outcome { UNSPECIFIED, FAILED, VERIFIED }

    record Policy(int replanAfter, int stopAfter) {
        static Policy from(Map<String, String> env) {
            int replan = threshold(env, "STUDIO_LOOP_REPLAN_AFTER");
            int stop = threshold(env, "STUDIO_LOOP_STOP_AFTER");
            if (stop <= replan) throw new IllegalArgumentException("Invalid STUDIO_LOOP_STOP_AFTER");
            return new Policy(replan, stop);
        }

        private static int threshold(Map<String, String> env, String key) {
            String value = env.get(key);
            if (value == null) value = io.agentstudio.agent.runtime.support.RuntimeDefaults.value(key, "");
            if (!value.matches("[1-9][0-9]?|100")) throw new IllegalArgumentException("Invalid " + key);
            return Integer.parseInt(value);
        }
    }

    private final Policy policy;

    LoopGuard() { this(Policy.from(Map.of())); }
    LoopGuard(Policy policy) { this.policy = policy; }

    static final String REPLAN = "No progress. Change the arguments, use a different approach, or explain the blocker. Do not repeat this request.";
    static final String BLOCKED = "Call skipped because it repeated an unchanged operation. " + REPLAN;
    static final String TAKEOVER = "Member stopped without completing the task. Replan, choose another member or report the blocker. Check any external effects first.";
    static final class Halt extends IllegalStateException {
        Halt(String code) { super(code); }
    }

    static String failureMessage(String code) {
        if (code.equals("MODEL_RESPONSE_UNAVAILABLE_INPUT_TOKEN_LIMIT"))
            return "输入超过成员的 Token 上限。请缩短输入、新建会话或调高该成员的最大输入 Token。";
        if (code.startsWith("MODEL_RESPONSE_UNAVAILABLE_"))
            return "模型暂时无法完成回复，已保留上次成功的对话。请稍后再试。";
        return switch (code) {
            case "RUNTIME_LOOP_STALLED" -> "连续尝试没有进展，已暂停重复操作。请核对已有结果或补充任务条件。";
            case "RUNTIME_RUN_INTERRUPTED" -> "运行中断，请核对已执行的操作后再继续。";
            case "RUNTIME_APPROVAL_TIMEOUT" -> "等待脚本审批超时，脚本未执行。请重新发起请求并及时确认。";
            case "RUNTIME_TOOL_TIMEOUT", "RUNTIME_TOOL_UNKNOWN" -> "工具结果未确认，请先查询执行状态，避免重复操作。";
            case "RUNTIME_MEMBER_LIMIT" -> "本轮团队协作已达到调用上限，请核对已完成的步骤。";
            case "RUNTIME_BUDGET_EXHAUSTED" -> "本轮已达到执行上限，任务未完成。";
            case "RUNTIME_ACCEPTANCE_FAILED" -> "任务未满足约定的交付条件，请核对执行结果。";
            default -> "会话执行失败，未自动重试。";
        };
    }

    private record Observation(String key, String fingerprint) {}

    private static final class Actor {
        final Map<String, String> results = new HashMap<>();
        final List<Observation> recent = new ArrayList<>();
        final Set<String> writes = new HashSet<>();
        final Set<String> blocked = new HashSet<>();
        String lastPlan;
        int stagnant;
        int refusals;
    }
    private final Map<String, Actor> actors = new HashMap<>();
    private Actor actor(String member) { return actors.computeIfAbsent(member, k -> new Actor()); }

    // JsonNode equality ignores object field order. Use sorted JSON and a fixed-length digest
    // to avoid retaining file contents, untrusted objects or customer data for the whole run.
    static String signature(String name, JsonNode args) {
        return digest(name + "\n" + canonical(args));
    }

    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            var out = SessionNode.JSON.createObjectNode();
            var fields = new TreeSet<String>();
            node.fieldNames().forEachRemaining(fields::add);
            for (var key : fields) out.set(key, canonical(node.get(key)));
            return out;
        }
        if (!node.isArray()) return node;
        var out = SessionNode.JSON.createArrayNode();
        node.forEach(item -> out.add(canonical(item)));
        return out;
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException unavailable) { throw new IllegalStateException(); }
    }

    synchronized boolean stalled(String member) {
        var a = actor(member);
        return a.refusals > 0 || a.stagnant >= policy.replanAfter();
    }

    synchronized boolean skip(String member, String key, boolean write) {
        var a = actor(member);
        if (a.stagnant >= policy.stopAfter()) throw new Halt("RUNTIME_LOOP_STALLED");
        if (!a.blocked.contains(key) && (!write || a.writes.add(key))) return false;
        if (++a.refusals > 1) throw new Halt("RUNTIME_LOOP_STALLED");
        return true;
    }

    // Plan tools execute entirely inside the SDK. Enforce the same ceiling before returning
    // the proposal to it. Rewording todos is not evidence of work done.
    synchronized boolean plan(String member, JsonNode tasks) {
        var a = actor(member);
        String key = signature("plan", tasks);
        if (skip(member, key, false)) throw new Halt("RUNTIME_LOOP_STALLED");
        boolean repeated = key.equals(a.lastPlan);
        if (repeated) a.blocked.add(key);
        if (a.lastPlan != null) a.stagnant++;
        a.lastPlan = key;
        return repeated || a.stagnant >= policy.replanAfter();
    }

    String observe(String member, String key, String result, boolean error, ObjectNode event) {
        return observe(member, key, result, error ? Outcome.FAILED : Outcome.UNSPECIFIED, event);
    }

    synchronized String observe(String member, String key, String result, Outcome outcome, ObjectNode event) {
        var a = actor(member);
        // An error is still a failed observation when the provider gives it a fresh request ID.
        // Never drop fields from the request signature or from successful business records.
        boolean failure = outcome == Outcome.FAILED || outcome == Outcome.UNSPECIFIED && failedEnvelope(result);
        String fingerprint = failure ? "failed" : digest(result);
        boolean unchanged = fingerprint.equals(a.results.get(key));
        boolean empty = failure || result.isBlank() || Set.of("null", "[]", "{}").contains(result.strip())
                || TAKEOVER.equals(result) || BLOCKED.equals(result);
        if (empty) a.recent.clear();
        else if (repeatedCycle(a, new Observation(key, fingerprint))) unchanged = true;
        if (unchanged) a.blocked.add(key);
        if (empty || unchanged) a.stagnant++;
        else {
            a.stagnant = 0;
            a.refusals = 0;
            // Start a new sequence after observable progress. Keep write deduplication for the turn.
            a.results.clear();
            a.blocked.clear();
            a.lastPlan = null;
        }
        a.results.put(key, fingerprint);
        if (unchanged || a.stagnant >= policy.replanAfter()) {
            event.put("loop_action", "replan");
            return result + "\n" + REPLAN;
        }
        return result;
    }

    // Alternating reads can each appear new. Only block after two adjacent, identical
    // sequences of calls AND results. A changed page or receipt is genuine progress.
    private boolean repeatedCycle(Actor actor, Observation last) {
        var history = actor.recent;
        history.add(last);
        if (history.size() > 2 * policy.stopAfter()) history.remove(0);
        int end = history.size();
        for (int width = 2; width <= end / 2; width++) {
            var cycle = history.subList(end - width, end);
            if (cycle.equals(history.subList(end - 2 * width, end - width))
                    && cycle.stream().anyMatch(item -> !item.key().equals(last.key()))) {
                cycle.forEach(item -> actor.blocked.add(item.key()));
                return true;
            }
        }
        return false;
    }

    private static boolean failedEnvelope(String result) {
        if (!result.stripLeading().startsWith("{")) return false;
        try {
            JsonNode node = SessionNode.JSON.reader()
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(result);
            return node.path("success").isBoolean() && !node.get("success").booleanValue()
                    || node.path("ok").isBoolean() && !node.get("ok").booleanValue()
                    || node.path("isError").booleanValue()
                    || Set.of("failed", "error").contains(node.path("status").asText().toLowerCase(Locale.ROOT));
        } catch (java.io.IOException notJson) {
            // Free-form tool output is allowed. Compare it verbatim.
            return false;
        }
    }
}
