package io.agentstudio.eval.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.security.EvalAccessGuard;
import io.agentstudio.eval.security.SecretScrubber;

import java.util.Collection;
import java.util.UUID;

/** Input scrubbing, plan validation, and canonical record assembly for evaluation suites. */
final class EvalSuiteNormalizer {
    private static final ObjectMapper JSON =
            new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private EvalSuiteNormalizer() {}

    static ObjectNode normalizeSuiteInput(ObjectNode raw, Collection<String> runtimeSecrets) {
        ObjectNode scrubbed = (ObjectNode) SecretScrubber.scrubJson(raw, runtimeSecrets);
        String name = scrubbed.path("name").asText("").trim();
        if (name.isEmpty()) {
            throw new EvalApiException(400, "Suite name is required");
        }
        if (name.length() > 120) {
            throw new EvalApiException(400, "Suite name exceeds 120 characters");
        }
        String appId = scrubbed.path("application_id").asText("default").trim();
        if (appId.isEmpty()) appId = "default";

        ObjectNode out = JSON.createObjectNode();
        out.put("application_id", truncate(appId, 128));
        out.put("name", name);
        out.put("description", scrubbed.path("description").asText(""));
        if (raw.has("evaluation_plan")) {
            validatePlan(raw.get("evaluation_plan"));
            out.set("evaluation_plan", scrubbed.get("evaluation_plan"));
        }

        ArrayNode defaultGraders = JSON.createArrayNode();
        if (scrubbed.has("default_graders") && scrubbed.get("default_graders").isArray()) {
            for (JsonNode g : scrubbed.get("default_graders")) {
                if (g.isObject()) defaultGraders.add(g);
            }
        }
        out.set("default_graders", defaultGraders);

        ArrayNode cases = JSON.createArrayNode();
        if (scrubbed.has("cases") && scrubbed.get("cases").isArray()) {
            int idx = 1;
            for (JsonNode c : scrubbed.get("cases")) {
                if (!c.isObject()) continue;
                ObjectNode item = ((ObjectNode) c).deepCopy();
                if (item.path("id").asText("").isBlank()) {
                    item.put("id", "case-" + idx);
                }
                if (item.path("name").asText("").isBlank()) {
                    item.put("name", "Case " + idx);
                }
                if (!item.has("expected_text")) item.put("expected_text", "");
                if (!item.has("must_call") || !item.get("must_call").isArray()) {
                    item.set("must_call", JSON.createArrayNode());
                }
                if (!item.has("must_not_call") || !item.get("must_not_call").isArray()) {
                    item.set("must_not_call", JSON.createArrayNode());
                }
                if (!item.has("expected_trajectory")
                        || !item.get("expected_trajectory").isArray()) {
                    item.set("expected_trajectory", JSON.createArrayNode());
                }
                if (item.path("trajectory_match_mode").asText("").isBlank()) {
                    item.put("trajectory_match_mode", "IN_ORDER");
                }
                if (!item.has("expected_outcome") || !item.get("expected_outcome").isObject()) {
                    item.set("expected_outcome", JSON.createObjectNode());
                }
                if (!item.has("rubrics") || !item.get("rubrics").isArray()) {
                    item.set("rubrics", JSON.createArrayNode());
                }
                if (!item.has("tags") || !item.get("tags").isArray()) {
                    item.set("tags", JSON.createArrayNode());
                }
                cases.add(item);
                idx++;
            }
        }
        out.set("cases", cases);
        return out;
    }

    static void validatePlan(JsonNode plan) {
        JsonNode threshold = plan.path("threshold");
        JsonNode seeds = plan.path("seeds");
        if (!plan.isObject()
                || plan.size() != 4
                || !validText(plan.path("scenario"))
                || !validText(plan.path("criteria"))
                || !threshold.isNumber()
                || !Double.isFinite(threshold.doubleValue())
                || threshold.doubleValue() < 0
                || threshold.doubleValue() > 1
                || !seeds.isArray()
                || seeds.isEmpty()
                || seeds.size() > 20) {
            throw new EvalApiException(400, "Invalid evaluation plan");
        }
        for (JsonNode seed : seeds) {
            if (!validText(seed.path("input"))) {
                throw new EvalApiException(400, "Invalid evaluation seed input");
            }
        }
    }

    private static boolean validText(JsonNode value) {
        if (!value.isTextual() || value.textValue().isBlank()) return false;
        String text = value.textValue();
        return text.codePointCount(0, text.length()) <= 4000;
    }

    static ObjectNode buildSuiteRecord(
            String suiteId,
            String versionId,
            int revision,
            ObjectNode input,
            String createdAt,
            String updatedAt) {
        ObjectNode rec = JSON.createObjectNode();
        rec.put("id", suiteId);
        rec.put("version_id", versionId);
        rec.put("revision", revision);
        rec.put("application_id", input.path("application_id").asText("default"));
        rec.put("name", input.path("name").asText());
        rec.put("description", input.path("description").asText(""));
        rec.set("default_graders", input.path("default_graders").deepCopy());
        rec.set("cases", input.path("cases").deepCopy());
        if (input.has("evaluation_plan")) {
            rec.set("evaluation_plan", input.get("evaluation_plan").deepCopy());
        }
        rec.put("created_at", createdAt);
        rec.put("updated_at", updatedAt);
        return rec;
    }

    static ObjectNode normalizeSkillSuiteInput(
            ObjectNode raw, Collection<String> runtimeSecrets) {
        ObjectNode scrubbed = (ObjectNode) SecretScrubber.scrubJson(raw, runtimeSecrets);
        String name = scrubbed.path("name").asText("").trim();
        if (name.isEmpty()) {
            throw new EvalApiException(400, "Skill evaluation suite name is required");
        }
        if (!scrubbed.has("skill") || !scrubbed.get("skill").isObject()) {
            throw new EvalApiException(400, "skill definition object is required");
        }
        ObjectNode skill = ((ObjectNode) scrubbed.get("skill")).deepCopy();
        if (skill.path("name").asText("").isBlank()) {
            throw new EvalApiException(400, "skill.name is required");
        }
        // Older clients can still edit a suite, but the category is no longer part of a new revision.
        skill.remove("skill_type");
        if (!skill.has("files") || !skill.get("files").isArray()) {
            skill.set("files", JSON.createArrayNode());
        }

        ObjectNode out = JSON.createObjectNode();
        out.put("name", truncate(name, 120));
        out.put("description", scrubbed.path("description").asText(""));
        out.set("skill", skill);
        out.set(
                "trigger_queries",
                scrubbed.has("trigger_queries") && scrubbed.get("trigger_queries").isArray()
                        ? scrubbed.get("trigger_queries").deepCopy()
                        : JSON.createArrayNode());
        out.set(
                "benchmark_cases",
                scrubbed.has("benchmark_cases") && scrubbed.get("benchmark_cases").isArray()
                        ? scrubbed.get("benchmark_cases").deepCopy()
                        : JSON.createArrayNode());
        return out;
    }

    static ObjectNode buildSkillSuiteRecord(
            String suiteId, int revision, ObjectNode input, String createdAt, String updatedAt) {
        ObjectNode rec = JSON.createObjectNode();
        rec.put("id", suiteId);
        rec.put("revision", revision);
        rec.put("name", input.path("name").asText());
        rec.put("description", input.path("description").asText(""));
        rec.set("skill", input.path("skill").deepCopy());
        rec.set("trigger_queries", input.path("trigger_queries").deepCopy());
        rec.set("benchmark_cases", input.path("benchmark_cases").deepCopy());
        rec.put("created_at", createdAt);
        rec.put("updated_at", updatedAt);
        return rec;
    }

    static String canonicalDigest(JsonNode node) {
        try {
            return EvalAccessGuard.sha256Hex(JSON.writeValueAsString(node));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize JSON", e);
        }
    }

    static String shortUuid() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
