package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.execution.LegacyExecutionProjection;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/** Match only trusted turn metadata. Arguments, returned files and model claims are not proof of activation. */
final class EvaluationSkillEvidence {
    private static final String LOAD = "load_skill_through_path";
    private final String script;
    private final boolean soleSkill;

    private EvaluationSkillEvidence(String script, boolean soleSkill) {
        this.script = script;
        this.soleSkill = soleSkill;
    }

    static EvaluationSkillEvidence bind(JsonNode pin, String versionId, JsonNode candidate, JsonNode baseline)
            throws Exception {
        // Compare copies only. A published definition and its registration are immutable.
        var without = comparable(candidate);
        boolean found = false;
        boolean others = false;
        for (var member : without.path("members")) {
            var skills = member.path("skills");
            if (skills.isMissingNode()) continue;
            if (!skills.isArray()) throw fail(422, "EVALUATION_SKILL_BINDING_REQUIRED");
            var retained = ((ObjectNode) member).putArray("skills");
            for (var item : skills) {
                if (!item.path("id").equals(pin.path("skill_id"))) {
                    retained.add(item);
                    others = true;
                } else {
                    if (!pin.path("published_version").asText().equals(item.path("revision").asText()))
                        throw fail(422, "EVALUATION_SKILL_BINDING_REQUIRED");
                    found = true;
                }
            }
            if (retained.isEmpty()) ((ObjectNode) member).remove("skills");
        }
        if (!found) throw fail(422, "EVALUATION_SKILL_BINDING_REQUIRED");
        if (baseline != null && !without.equals(comparable(baseline)))
            throw fail(422, "EVALUATION_SKILL_BASELINE_MISMATCH");
        // NativeToolTurns uses the published resource version UUID, not a mutable workspace ID.
        return new EvaluationSkillEvidence("studio_skill_" + hash(versionId).substring(0, 24), !others);
    }

    private static ObjectNode comparable(JsonNode definition) {
        if (!definition.isObject() || !definition.path("members").isArray())
            throw fail(422, "EVALUATION_SKILL_BINDING_REQUIRED");
        ObjectNode copy = definition.deepCopy();
        if (copy.path("presentation") instanceof ObjectNode presentation) presentation.remove("versionId");
        for (var member : copy.path("members")) {
            if (!(member instanceof ObjectNode binding)) throw fail(422, "EVALUATION_SKILL_BINDING_REQUIRED");
            if (binding.path("skills").isArray() && binding.path("skills").isEmpty()) binding.remove("skills");
        }
        return copy;
    }

    private record Invocation(String name, String source, String member) {}

    String activation(EvaluationTarget target, boolean candidate) {
        String runId = target.run().path("id").asText();
        var events = LegacyExecutionProjection.forRun(target.events(), runId);
        if (runId.isBlank() || events.isEmpty()) return "unknown";
        var pending = new HashMap<String, Invocation>();
        var seen = new HashSet<String>();
        boolean activated = false;
        boolean failed = false;
        boolean ambiguous = false;
        for (var event : events) {
            String type = LegacyExecutionProjection.type(event);
            boolean start = EvaluationTarget.isToolCall(event);
            if (!start && !"tool.result".equals(type) && !"agent.tool_result".equals(type)) continue;
            String name = EvaluationTarget.toolName(event);
            var payload = event.path("payload");
            String id = callId(payload);
            if (!LOAD.equals(name) && !script.equals(name)) {
                if (name == null || pending.containsKey(id)) return "unknown";
                continue;
            }
            if (id.isBlank() || event.path("truncated").asBoolean() || payload.path("truncated").asBoolean())
                return "unknown";
            var action = new Invocation(name, event.path("source").asText(), payload.path("member_instance_id").asText());
            if (start) {
                if (!seen.add(id)) return "unknown";
                pending.put(id, action);
                continue;
            }
            if (!action.equals(pending.remove(id)) || !payload.path("isError").isBoolean()) return "unknown";
            // A generic load can reference any mounted Skill. No guessing from model-supplied text.
            if (LOAD.equals(name) && !soleSkill) {
                ambiguous = true;
                continue;
            }
            if (!candidate) return "unknown";
            if (payload.get("isError").booleanValue()) failed = true;
            else activated = true;
        }
        if (!pending.isEmpty()) return "unknown";
        if (failed) return "failed";
        if (activated) return "loaded";
        return candidate && ambiguous ? "unknown" : "absent";
    }

    private static String callId(JsonNode payload) {
        String value = "";
        for (String key : List.of("toolCallId", "tool_call_id", "tool_use_id")) {
            if (!payload.has(key)) continue;
            String field = payload.get(key).textValue();
            if (field == null || field.isBlank() || !value.isEmpty() && !value.equals(field)) return "";
            value = field;
        }
        return value;
    }
}
