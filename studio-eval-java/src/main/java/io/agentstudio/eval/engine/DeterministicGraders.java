package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deterministic text, regex, JSON Schema, and ROUGE-1 response graders. */
final class DeterministicGraders {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SchemaRegistry SCHEMA_REGISTRY =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
    private static final Pattern CODE_FENCE_JSON =
            Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);

    private DeterministicGraders() {}

    static ObjectNode exactMatch(
            String name, JsonNode evalCase, JsonNode transcript, double threshold, JsonNode params) {
        String expected =
                params.has("expected") ? params.path("expected").asText("") : evalCase.path("expected_text").asText("");
        String actual = transcript.path("output_text").asText("");
        boolean caseSensitive = params.path("case_sensitive").asBoolean(false);
        String a = caseSensitive ? actual.trim() : actual.trim().toLowerCase(Locale.ROOT);
        String b = caseSensitive ? expected.trim() : expected.trim().toLowerCase(Locale.ROOT);
        boolean matched = !b.isEmpty() && a.equals(b);
        double score = matched ? 1.0 : 0.0;
        return GraderEngine.result(
                name,
                "exact_match",
                "code",
                score,
                threshold,
                score >= threshold,
                matched ? "exact_match" : "mismatch",
                matched ? "Output matched expected text exactly." : "Output differed from expected text.",
                "deterministic");
    }

    static ObjectNode contains(
            String name, JsonNode evalCase, JsonNode transcript, double threshold, JsonNode params) {
        String actual = transcript.path("output_text").asText("").toLowerCase(Locale.ROOT);
        List<String> targets = GraderEngine.extractStringList(params, "substrings");
        if (targets.isEmpty() && params.has("substring")) {
            targets = List.of(params.path("substring").asText(""));
        }
        if (targets.isEmpty() && !evalCase.path("expected_text").asText("").isBlank()) {
            targets = List.of(evalCase.path("expected_text").asText(""));
        }
        if (targets.isEmpty()) {
            return GraderEngine.result(
                    name, "contains", "code", 1.0, threshold, true, "no_targets",
                    "No required substrings configured.", "deterministic");
        }
        int hit = 0;
        List<String> missing = new ArrayList<>();
        for (String t : targets) {
            if (t.isBlank() || actual.contains(t.toLowerCase(Locale.ROOT))) {
                hit++;
            } else {
                missing.add(t);
            }
        }
        double score = EvalMetrics.round4((double) hit / targets.size());
        boolean passed = score >= threshold;
        String exp =
                missing.isEmpty()
                        ? "Matched all " + targets.size() + " required substrings."
                        : "Missing substrings: " + String.join(", ", missing);
        return GraderEngine.result(
                name, "contains", "code", score, threshold, passed,
                passed ? "pass" : "missing_substring", exp, "deterministic");
    }

    static ObjectNode notContains(
            String name, JsonNode transcript, double threshold, JsonNode params) {
        String actual = transcript.path("output_text").asText("").toLowerCase(Locale.ROOT);
        List<String> forbidden = GraderEngine.extractStringList(params, "forbidden");
        if (forbidden.isEmpty()) forbidden = GraderEngine.extractStringList(params, "substrings");
        if (forbidden.isEmpty()) {
            return GraderEngine.result(
                    name, "not_contains", "code", 1.0, threshold, true, "clean",
                    "No forbidden patterns configured.", "deterministic");
        }
        List<String> hits = new ArrayList<>();
        for (String f : forbidden) {
            if (!f.isBlank() && actual.contains(f.toLowerCase(Locale.ROOT))) {
                hits.add(f);
            }
        }
        double score = hits.isEmpty() ? 1.0 : 0.0;
        boolean passed = score >= threshold;
        return GraderEngine.result(
                name,
                "not_contains",
                "code",
                score,
                threshold,
                passed,
                passed ? "clean" : "forbidden_hit",
                hits.isEmpty() ? "No forbidden strings found." : "Found forbidden strings: " + String.join(", ", hits),
                "deterministic");
    }

    static ObjectNode regex(String name, JsonNode transcript, double threshold, JsonNode params) {
        String patternText = params.path("pattern").asText("");
        if (patternText.isBlank()) {
            return GraderEngine.result(
                    name, "regex", "code", 1.0, threshold, true, "no_pattern",
                    "No regex pattern specified.", "deterministic");
        }
        try {
            Pattern p = Pattern.compile(patternText, Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
            boolean matched = p.matcher(transcript.path("output_text").asText("")).find();
            double score = matched ? 1.0 : 0.0;
            return GraderEngine.result(
                    name,
                    "regex",
                    "code",
                    score,
                    threshold,
                    score >= threshold,
                    matched ? "regex_match" : "regex_miss",
                    matched ? "Output matched regex pattern." : "Output did not match required regex.",
                    "deterministic");
        } catch (Exception badRegex) {
            return GraderEngine.result(
                    name, "regex", "code", 0.0, threshold, false, "invalid_regex",
                    "Invalid regex syntax.", "deterministic");
        }
    }

    static ObjectNode jsonSchema(String name, JsonNode transcript, double threshold, JsonNode params) {
        JsonNode schemaNode = params.path("schema");
        if (!schemaNode.isObject()) {
            return GraderEngine.result(
                    name, "json_schema", "code", 1.0, threshold, true, "no_schema",
                    "No JSON Schema configured.", "deterministic");
        }
        String raw = transcript.path("output_text").asText("").trim();
        Matcher fence = CODE_FENCE_JSON.matcher(raw);
        String candidate = fence.find() ? fence.group(1).trim() : raw;
        try {
            JsonNode instance = JSON.readTree(candidate);
            Schema schema = SCHEMA_REGISTRY.getSchema(schemaNode);
            List<Error> errors = schema.validate(instance);
            if (errors.isEmpty()) {
                return GraderEngine.result(
                        name, "json_schema", "code", 1.0, threshold, 1.0 >= threshold,
                        "schema_valid", "JSON output satisfied Draft 2020-12 schema.", "deterministic");
            }
            List<String> msgs = new ArrayList<>();
            for (int i = 0; i < Math.min(3, errors.size()); i++) {
                msgs.add(errors.get(i).getMessage());
            }
            return GraderEngine.result(
                    name,
                    "json_schema",
                    "code",
                    0.0,
                    threshold,
                    false,
                    "schema_invalid",
                    "Schema validation errors (" + errors.size() + "): " + String.join("; ", msgs),
                    "deterministic");
        } catch (Exception parseErr) {
            return GraderEngine.result(
                    name,
                    "json_schema",
                    "code",
                    0.0,
                    threshold,
                    false,
                    "invalid_json",
                    "Output is not valid JSON matching schema.",
                    "deterministic");
        }
    }

    static ObjectNode responseMatch(
            String name, JsonNode evalCase, JsonNode transcript, double threshold) {
        String expected = evalCase.path("expected_text").asText("");
        if (expected.isBlank()) {
            return GraderEngine.result(
                    name, "response_match", "code", 1.0, threshold, true, "no_reference",
                    "No expected_text specified.", "deterministic");
        }
        String actual = transcript.path("output_text").asText("");
        double f1 = EvalMetrics.rouge1F1(expected, actual);
        boolean passed = f1 >= threshold;
        return GraderEngine.result(
                name,
                "response_match",
                "code",
                f1,
                threshold,
                passed,
                passed ? "match" : "low_similarity",
                String.format(Locale.ROOT, "CJK+Latin ROUGE-1 F1=%.4f (threshold=%.2f)", f1, threshold),
                "deterministic");
    }
}
