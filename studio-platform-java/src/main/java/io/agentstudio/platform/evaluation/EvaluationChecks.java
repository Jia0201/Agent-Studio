package io.agentstudio.platform.evaluation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.platform.resources.EvaluationSkillRunner;
import io.agentstudio.platform.resources.SkillWorkspaceApi;
import io.agentstudio.platform.validation.RequestFields;

/** Deterministic checks use the platform's permission-checked search and script sandbox APIs.
 * Only results are shared with evaluation, never source documents or the full script response. */
public final class EvaluationChecks {
    private final KnowledgeService knowledge;
    private final EvaluationSkillRunner skills;

    public EvaluationChecks(KnowledgeService knowledge, SkillWorkspaceApi skills) {
        this.knowledge = knowledge;
        this.skills = new EvaluationSkillRunner(skills);
    }

    EvaluationRuntime.Experiment prepareSkill(Actor actor, JsonNode suite, JsonNode job, EvaluationRuntime runtime)
            throws Exception {
        String version = skills.verifyPublished(actor, suite.path("skill"));
        return runtime.prepareSkill(actor, suite, job, version);
    }

    EvaluationRuntime.Experiment prepare(Actor actor, JsonNode suite, String kind) {
        if ("knowledge".equals(kind)) {
            String source = suite.path("application_id").asText();
            if (!source.startsWith("knowledge:") || knowledge == null) throw fail(422, "EVALUATION_KNOWLEDGE_UNAVAILABLE");
            String base = RequestFields.uuid(source.substring("knowledge:".length()));
            return (version, sample, key, conversation) -> {
                var search = JSON.createObjectNode().put("query", sample.get("input").asText()).put("mode", "auto");
                var result = knowledge.test(actor, base, search);
                int rank = 0;
                String expected = sample.get("expected_text").asText().strip();
                for (var hit : result.path("hits")) {
                    rank++;
                    if (!expected.isEmpty() && (hit.at("/chunk/text").asText().contains(expected)
                            || expected.equals(hit.path("name").asText())))
                        return JSON.createObjectNode().put("passed", true).put("rank", rank)
                                .put("document_id", hit.path("documentId").asText());
                }
                return JSON.createObjectNode().put("passed", false).put("rank", 0);
            };
        }
        var pin = suite.path("skill");
        if (!pin.hasNonNull("content_digest") || !pin.hasNonNull("published_version"))
            throw fail(422, "EVALUATION_SKILL_VERSION_REQUIRED");
        for (var item : suite.path("benchmark_cases")) input(item);
        return (version, sample, key, conversation) -> {
            String operation = RequestFields.versionId(actor, key, pin.path("skill_id"));
            var output = skills.run(actor, pin, operation, input(sample));
            if (!"succeeded".equals(output.path("status").asText()) || !output.path("output").isTextual())
                throw fail(422, "EVALUATION_SCRIPT_FAILED");
            String text = output.get("output").asText();
            boolean passed = true;
            for (var term : sample.path("expected_assertions")) passed &= text.contains(term.textValue());
            for (var term : sample.path("forbidden_patterns")) passed &= !text.contains(term.asText());
            // File artifacts cannot be verified from stdout.
            boolean review = sample.path("expected_files").size() > 0 || sample.path("rubrics").size() > 0;
            return JSON.createObjectNode().put("passed", passed && !review).put("needs_review", review)
                    .put("operation_id", operation).put("output", text.substring(0,
                            text.offsetByCodePoints(0, Math.min(256, text.codePointCount(0, text.length())))));
        };
    }

    private static JsonNode input(JsonNode item) {
        try {
            var value = JSON.readerFor(JsonNode.class).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).<JsonNode>readValue(item.path("prompt").asText());
            if (value == null || !value.isObject() || !item.path("expected_assertions").isArray()
                    || item.path("expected_assertions").isEmpty()) throw new IllegalArgumentException();
            for (var term : item.path("expected_assertions"))
                if (!term.isTextual() || term.asText().isBlank()) throw new IllegalArgumentException();
            return value;
        } catch (Exception invalid) {
            throw fail(422, "EVALUATION_SCRIPT_INPUT_INVALID");
        }
    }
}
