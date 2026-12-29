package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.evaluation.EvaluationRuntime;
import io.agentstudio.platform.execution.BuilderRuntime;

import java.util.List;
import java.util.regex.Pattern;

/** A trial sends the unmodified question to a published version. Expectations only reach the evaluator. */
final class EvaluationSkillTrial implements EvaluationRuntime.Experiment {
    private static final Pattern PERSONAL = Pattern.compile(
            "(?<!\\d)1[3-9]\\d{9}(?!\\d)|(?<![\\w.+-])[\\w.+-]++@[\\w.-]+\\.[A-Za-z]{2,}");
    private final String candidate;
    private final String baseline;
    private final EvaluationSkillEvidence evidence;
    private final double threshold;
    private final Target target;
    private final BuilderRuntime.EvaluationTurn judge;

    @FunctionalInterface
    interface Target {
        EvaluationTarget dispatch(String version, String question, String key) throws Exception;
    }

    EvaluationSkillTrial(String candidate, String baseline, EvaluationSkillEvidence evidence, double threshold,
            Target target, BuilderRuntime.EvaluationTurn judge) {
        this.candidate = candidate;
        this.baseline = baseline;
        this.evidence = evidence;
        this.threshold = threshold;
        this.target = target;
        this.judge = judge;
    }

    static void validate(JsonNode suite) {
        var queries = suite.path("trigger_queries");
        var tasks = suite.path("benchmark_cases");
        if (!queries.isArray() || !tasks.isArray() || queries.isEmpty() && tasks.isEmpty())
            throw fail(422, "EVALUATION_INVALID_CASES");
        for (var row : queries) {
            if (!text(row.path("query")) || !row.path("should_trigger").isBoolean() || row.has("prompt"))
                throw fail(422, "EVALUATION_INVALID_CASES");
        }
        for (var row : tasks) {
            if (!text(row.path("prompt")) || row.has("query")
                    || row.path("expected_assertions").isEmpty() && row.path("rubrics").isEmpty())
                throw fail(422, "EVALUATION_INVALID_CASES");
            for (String field : List.of("expected_assertions", "forbidden_patterns", "expected_files", "rubrics")) {
                var list = row.path(field);
                if (list.isMissingNode()) continue;
                if (!list.isArray()) throw fail(422, "EVALUATION_INVALID_CASES");
                for (var value : list) if (!text(value)) throw fail(422, "EVALUATION_INVALID_CASES");
            }
        }
        EvaluationAgent.checkContent(queries);
        EvaluationAgent.checkContent(tasks);
    }

    private static boolean text(JsonNode node) {
        return node.isTextual() && !node.textValue().isBlank();
    }

    @Override
    public ObjectNode observe(String version, JsonNode sample, String key, String conversation) throws Exception {
        boolean trigger = sample.has("query");
        boolean with = candidate.equals(version);
        if (!with && (trigger || baseline == null || !baseline.equals(version)))
            throw fail(409, "CONFIGURATION_VERSION_MISMATCH");
        if (!trigger && judge == null) throw fail(422, "EVALUATION_MODEL_UNAVAILABLE");
        String question = sample.path(trigger ? "query" : "prompt").textValue();
        var actual = target.dispatch(version, question, key);
        var transcript = EvaluationAgent.transcript(actual.run(), actual.events(), actual.elapsedMillis());
        EvaluationAgent.checkContent(transcript);
        String output = transcript.path("output_text").textValue();
        var row = JSON.createObjectNode().put("run_id", transcript.path("run_id").asText())
                .put("latency_ms", transcript.path("latency_ms").asLong())
                .put("output", summary(output)).put("activation", evidence.activation(actual, with));
        // The gateway projection does not guarantee token accounting. Never estimate it from the text.
        if (trigger) return row;
        String input = judgeContext(sample, transcript).put("skill_activation", row.get("activation").asText()).toString();
        if (input.length() > 96_000) throw fail(422, "EVALUATION_INPUT_LIMIT");
        var result = judge.run(input, hash("skill/judge/" + key), conversation);
        var verdict = EvaluationAgent.verdict(result, threshold);
        verdict.put("explanation", summary(verdict.path("explanation").textValue()));
        row.set("judge", verdict);
        return row.put("assertions_passed", assertions(sample, output));
    }

    private static ObjectNode judgeContext(JsonNode sample, ObjectNode transcript) {
        var context = JSON.createObjectNode();
        context.set("scenario", sample.path("name").isTextual() ? sample.get("name") : sample.get("prompt"));
        context.set("input", sample.get("prompt"));
        var criteria = context.putObject("criteria");
        for (String field : List.of("expected_assertions", "forbidden_patterns", "expected_files"))
            if (sample.has(field)) criteria.set(field, sample.get(field));
        if (sample.has("rubrics")) context.set("rubrics", sample.get("rubrics"));
        context.set("output_text", transcript.get("output_text"));
        context.set("tool_calls", transcript.get("tool_calls"));
        return context;
    }

    private static boolean assertions(JsonNode sample, String output) {
        for (var term : sample.path("expected_assertions")) if (!output.contains(term.textValue())) return false;
        for (var term : sample.path("forbidden_patterns")) if (output.contains(term.textValue())) return false;
        return true;
    }

    private static String summary(String text) {
        String safe = PERSONAL.matcher(text).replaceAll("[REDACTED]");
        return safe.codePointCount(0, safe.length()) > 256 ? safe.substring(0, safe.offsetByCodePoints(0, 256)) : safe;
    }
}
