package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.persistence.EvalRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** A batch manifest owns aggregate statistics. Evidence and human reviews stay on each immutable part. */
final class BatchReports {
    private static final ContractValidator ASSEMBLE =
            new ContractValidator("evaluation-agent.v1.schema.json", "assemble");

    static void selectCases(ObjectNode suite, JsonNode batch) {
        int offset = batch.get("offset").intValue();
        int count = batch.get("count").intValue();
        var cases = suite.path("cases");
        require(cases.size() == batch.get("total").intValue() && offset <= cases.size() - count);
        var selected = suite.putArray("cases");
        for (int i = offset; i < offset + count; i++) selected.add(cases.get(i));
    }

    static ObjectNode assemble(EvalRepository repository, EvalScope scope, ObjectNode input,
            Collection<String> secrets) {
        require(ASSEMBLE.valid(input));
        var report = input.objectNode();
        var parts = report.putArray("parts");
        var summary = report.putObject("summary");
        int next = 0;
        int total = 0;
        boolean review = false;
        var candidate = new java.util.ArrayList<ObjectNode>();
        var baseline = new java.util.ArrayList<ObjectNode>();
        var runs = new HashSet<String>();
        for (JsonNode id : input.get("parts")) {
            require(id.asText().startsWith("part-"));
            ObjectNode part = repository.getExperiment(scope, id.asText());
            require(part != null && "completed".equals(part.path("status").asText()));
            var batch = part.path("batch");
            require(input.get("id").equals(batch.get("id")) && batch.path("offset").asInt(-1) == next);
            if (next == 0) {
                total = batch.path("total").asInt();
                report.put("created_at", part.get("created_at").asText());
            }
            for (String key : List.of("suite_id", "suite_version_id", "application_id", "runner", "name",
                    "suite_name", "judge_deployment_id", "trials", "candidate_version_id", "baseline_version_id", "context_mode")) {
                if (next == 0 && part.has(key)) report.set(key, part.get(key));
                require(report.path(key).equals(part.path(key)));
            }
            int count = batch.path("count").asInt();
            var stats = part.path("summary");
            require(total == batch.path("total").asInt() && count > 0 && count == stats.path("total_cases").asInt());
            for (var row : part.path("trial_results")) {
                require(runs.add(row.at("/transcript/run_id").asText()) && runs.add(row.path("judge_run_id").asText()));
                for (var turn : row.at("/transcript/context_turns")) require(runs.add(turn.path("run_id").asText()));
            }
            for (var stat : part.path("case_stats")) {
                ("candidate".equals(stat.path("version_label").asText()) ? candidate : baseline).add((ObjectNode) stat);
            }
            for (String key : List.of("total_cases", "total_trials", "candidate_passed_cases",
                    "candidate_flaky_cases", "candidate_failed_cases"))
                summary.put(key, summary.path(key).asLong() + stats.path(key).asLong());
            for (String key : AVERAGES)
                summary.put(key, summary.path(key).asDouble() + stats.path(key).asDouble() * count);
            summary.put("total_cost_usd", summary.path("total_cost_usd").asDouble() + stats.path("total_cost_usd").asDouble());
            review |= !"pass".equals(part.path("release_gate").asText());
            parts.addObject().put("id", id.asText()).put("offset", next).put("count", count)
                    .put("passed", stats.path("candidate_passed_cases").asInt());
            next += count;
        }
        require(next == total && total > 0 && candidate.size() == total);
        for (String key : AVERAGES) summary.put(key, EvalMetrics.round4(summary.path(key).asDouble() / total));
        if (!baseline.isEmpty()) {
            require(baseline.size() == total);
            var comparison = EvalMetrics.computeBaselineComparison(candidate, baseline);
            if (review) comparison.put("release_gate", "review_required");
            report.set("comparison", comparison);
        }
        report.put("id", "exp-" + UUID.randomUUID()).put("status", "completed")
                .put("completed_at", Instant.now().toString()).put("release_gate", review ? "review_required" : "pass");
        report.putArray("case_stats");
        report.putArray("trial_results");
        return repository.saveExperiment(scope, report, secrets);
    }

    private static final List<String> AVERAGES = List.of("candidate_pass_rate", "candidate_pass_at_k",
            "candidate_pass_power_k", "candidate_avg_score", "avg_latency_ms");

    private static void require(boolean valid) {
        if (!valid) throw new EvalApiException(400, "Invalid experiment batch");
    }
}
