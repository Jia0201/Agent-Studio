package io.agentstudio.eval.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** CamelCase conversion helpers for legacy Studio Platform evaluation compatibility routes. */
final class EvalLegacyCompat {
    private static final ObjectMapper JSON = new ObjectMapper();

    private EvalLegacyCompat() {}

    static ObjectNode fromLegacySuite(ObjectNode legacy) {
        ObjectNode out = JSON.createObjectNode();
        out.put("application_id", legacy.path("applicationId").asText(legacy.path("application_id").asText("default")));
        out.put("name", legacy.path("name").asText(""));
        out.put("description", legacy.path("description").asText(""));
        out.set("default_graders", legacy.path("defaultGraders").isArray() ? legacy.path("defaultGraders") : JSON.createArrayNode());
        ArrayNode cases = JSON.createArrayNode();
        JsonNode rawCases = legacy.has("cases") ? legacy.get("cases") : JSON.createArrayNode();
        for (JsonNode c : rawCases) {
            if (!c.isObject()) continue;
            ObjectNode item = JSON.createObjectNode();
            item.put("id", c.path("id").asText(""));
            item.put("name", c.path("name").asText(""));
            item.put("input", c.path("input").asText(""));
            item.put("expected_text", c.path("expectedText").asText(c.path("expected_text").asText("")));
            item.set("must_call", c.has("mustCall") ? c.get("mustCall") : c.path("must_call"));
            item.set("must_not_call", c.has("mustNotCall") ? c.get("mustNotCall") : c.path("must_not_call"));
            item.set("expected_trajectory", c.has("expectedTrajectory") ? c.get("expectedTrajectory") : c.path("expected_trajectory"));
            item.put("trajectory_match_mode", c.path("trajectoryMatchMode").asText(c.path("trajectory_match_mode").asText("IN_ORDER")));
            item.set("expected_outcome", c.has("expectedOutcome") ? c.get("expectedOutcome") : c.path("expected_outcome"));
            item.set("rubrics", c.has("rubrics") ? c.get("rubrics") : JSON.createArrayNode());
            cases.add(item);
        }
        out.set("cases", cases);
        return out;
    }

    static ObjectNode toLegacySuite(ObjectNode s) {
        ObjectNode out = JSON.createObjectNode();
        out.put("id", s.path("id").asText());
        out.put("versionId", s.path("version_id").asText());
        out.put("revision", s.path("revision").asInt(1));
        out.put("applicationId", s.path("application_id").asText());
        out.put("name", s.path("name").asText());
        out.put("description", s.path("description").asText(""));
        out.set("cases", s.path("cases"));
        out.put("createdAt", s.path("created_at").asText());
        out.put("updatedAt", s.path("updated_at").asText());
        return out;
    }

    static ObjectNode toLegacyBatch(ObjectNode exp) {
        ObjectNode out = JSON.createObjectNode();
        out.put("id", exp.path("id").asText());
        out.put("suiteId", exp.path("suite_id").asText());
        out.put("applicationId", exp.path("application_id").asText());
        out.put("candidateVersionId", exp.path("candidate_version_id").asText());
        if (exp.path("baseline_version_id").isTextual()) {
            out.put("baselineVersionId", exp.path("baseline_version_id").asText());
        }
        out.put("status", exp.path("status").asText("completed"));
        out.put("passRate", exp.path("summary").path("candidate_pass_rate").asDouble(0.0));
        out.put("avgScore", exp.path("summary").path("candidate_avg_score").asDouble(0.0));
        out.set("caseStats", exp.path("case_stats"));
        out.set("comparison", exp.path("comparison"));
        out.put("createdAt", exp.path("created_at").asText());
        return out;
    }
}
