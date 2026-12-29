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
import java.util.Set;
import java.util.UUID;

/** Score only observations from the authenticated platform. Neither labels nor aggregate counts
 * supplied by a client are sufficient to pass a case. */
final class SkillAgentReports {
    private static final String SCHEMA = "evaluation-agent.v1.schema.json";
    private static final ContractValidator JOB = new ContractValidator(SCHEMA, "skillAgentJob");
    private static final ContractValidator EVIDENCE = new ContractValidator(SCHEMA, "skillEvidence");
    private static final ContractValidator TRIGGER = new ContractValidator(SCHEMA, "skillTrigger");
    private static final ContractValidator TASK = new ContractValidator(SCHEMA, "skillTask");
    private static final ContractValidator BATCH = new ContractValidator(SCHEMA, "batch");
    private static final ContractValidator ASSEMBLY = new ContractValidator(SCHEMA, "assemble");

    private final Set<String> runs = new HashSet<>();
    private int passed;
    private int reviews;
    private int baselinePassed;
    private int compared;
    private int paired;
    private int difference;
    private int triggerAttempts;
    private int unknownTriggers;
    private int truePositive;
    private int falsePositive;
    private int falseNegative;

    static ObjectNode save(EvalRepository repository, EvalScope scope, ObjectNode input, Collection<String> secrets) {
        var job = input.deepCopy();
        var rows = job.remove("results");
        var batch = job.remove("batch");
        var assembly = job.remove("assembly");
        require(JOB.valid(job) && !job.path("candidate_version_id").equals(job.path("baseline_version_id")));
        var suite = repository.getSkillSuite(scope, job.get("suite_id").asText());
        if (suite == null || !suite.path("revision").equals(job.get("revision")))
            throw new EvalApiException(409, "Skill evaluation version changed");
        var pin = suite.path("skill");
        require(pin.path("skill_id").asText().matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                && pin.path("published_version").asText().matches("[1-9][0-9]{0,17}")
                && pin.path("content_digest").asText().matches("[0-9a-f]{64}"));
        var triggers = suite.path("trigger_queries");
        var tasks = suite.path("benchmark_cases");
        boolean comparison = job.has("baseline_version_id");
        int total = triggers.size() + tasks.size();
        require(total > 0 && triggers.isArray() && tasks.isArray()
                && (!tasks.isEmpty() || !comparison) && tasks.isEmpty() != job.has("judge_deployment_id")
                && job.get("confirmed_run_count").asLong() == (total + (comparison ? (long) tasks.size() : 0)) * job.get("trials").asLong());
        var stats = new SkillAgentReports();
        var report = job.deepCopy();
        int count = total;
        if (assembly != null) {
            require(rows == null && batch == null && ASSEMBLY.valid(assembly));
            stats.assemble(repository, scope, job, assembly, total, report);
        } else {
            int start = 0;
            if (batch != null) {
                require(BATCH.valid(batch) && total == batch.path("total").asInt());
                start = batch.get("offset").asInt();
                count = batch.get("count").asInt();
                require(start <= total - count);
                report.set("batch", batch);
            }
            require(rows != null && rows.isArray() && rows.size() == count);
            for (int n = 0; n < count; n++) {
                int index = start + n;
                boolean trigger = index < triggers.size();
                var sample = trigger ? triggers.get(index) : tasks.get(index - triggers.size());
                require((trigger ? TRIGGER : TASK).valid(sample));
                stats.score(rows.get(n), sample, trigger, job);
            }
            report.set("results", rows);
        }
        String now = Instant.now().toString();
        report.put("runner", "skill_agent").put("id", (batch == null ? "check-" : "part-") + UUID.randomUUID())
                .put("suite_version_id", "revision-" + job.path("revision").asText())
                .put("skill_id", pin.path("skill_id").asText()).put("published_version", pin.path("published_version").asText())
                .put("status", "completed").put("name", suite.path("name").asText())
                .put("created_at", now).put("completed_at", now)
                .put("release_gate", stats.passed == count && stats.reviews == 0 ? "pass" : "review_required");
        var summary = report.putObject("summary").put("total_cases", count).put("candidate_passed_cases", stats.passed)
                .put("candidate_failed_cases", count - stats.passed).put("review_cases", stats.reviews)
                .put("candidate_pass_rate", (double) stats.passed / count)
                .put("baseline_passed_cases", stats.baselinePassed).put("baseline_cases", stats.compared);
        stats.metrics(summary);
        return repository.saveExperiment(scope, report, secrets);
    }

    private void score(JsonNode row, JsonNode sample, boolean trigger, JsonNode job) {
        boolean compare = !trigger && job.has("baseline_version_id");
        var attempts = row.path("attempts");
        require(row.isObject() && row.size() == 3 && sample.get("id").equals(row.get("case_id"))
                && (trigger ? "trigger" : "benchmark").equals(row.path("type").textValue())
                && attempts.isArray() && attempts.size() == job.get("trials").asInt());
        boolean pass = true, review = false, baseline = true;
        for (var attempt : attempts) {
            require(attempt.isObject() && attempt.size() == (compare ? 2 : 1));
            for (String side : compare ? BOTH : SINGLE) {
                var evidence = attempt.path(side);
                require(EVIDENCE.valid(evidence));
                unique(evidence);
                String activation = evidence.get("activation").textValue();
                boolean uncertain = activation.equals("unknown");
                boolean ok;
                if (trigger) {
                    require(!evidence.has("judge") && !evidence.has("assertions_passed"));
                    ok = activation.equals(sample.get("should_trigger").asBoolean() ? "loaded" : "absent");
                } else {
                    var judge = evidence.path("judge");
                    require(judge.isObject() && evidence.has("assertions_passed")
                            && judge.get("threshold").asDouble() == job.get("threshold").asDouble());
                    boolean meaningful = judge.get("meaningful").booleanValue();
                    boolean pending = judge.get("needs_review").booleanValue();
                    String label = !meaningful ? "not_meaningful" : pending ? "review_required" :
                            judge.get("score").asDouble() >= job.get("threshold").asDouble() ? "good_case" : "bad_case";
                    require(label.equals(judge.get("label").textValue()));
                    uncertain |= !meaningful || pending || !sample.path("expected_files").isEmpty();
                    ok = label.equals("good_case") && evidence.get("assertions_passed").booleanValue()
                            && activation.equals(side.equals("candidate") ? "loaded" : "absent");
                }
                ((ObjectNode) evidence).put("passed", ok && !uncertain).put("needs_review", uncertain);
                if (side.equals("candidate")) pass &= ok && !uncertain;
                else baseline &= ok && !uncertain;
                review |= uncertain;
            }
        }
        if (trigger) ((ObjectNode) row).put("should_trigger", sample.get("should_trigger").booleanValue());
        if (compare) ((ObjectNode) row).put("baseline_passed", baseline);
        ((ObjectNode) row).put("passed", pass).put("needs_review", review);
        count(row);
    }

    private static final String[] SINGLE = {"candidate"};
    private static final String[] BOTH = {"candidate", "baseline"};

    private void count(JsonNode row) {
        if (row.path("passed").asBoolean()) passed++;
        if (row.path("needs_review").asBoolean()) reviews++;
        if (row.has("baseline_passed")) {
            compared++;
            if (row.get("baseline_passed").asBoolean()) baselinePassed++;
            if (!row.path("needs_review").asBoolean()) {
                paired++;
                difference += (row.get("passed").asBoolean() ? 1 : 0) - (row.get("baseline_passed").asBoolean() ? 1 : 0);
            }
        }
        if (!row.has("should_trigger")) return;
        // Count each observed turn. A failed call is a miss on a positive and an unwanted call on a negative.
        boolean expected = row.get("should_trigger").booleanValue();
        for (var attempt : row.path("attempts")) {
            triggerAttempts++;
            String activation = attempt.at("/candidate/activation").asText();
            if ("unknown".equals(activation)) unknownTriggers++;
            else if (expected && "loaded".equals(activation)) truePositive++;
            else if (expected) falseNegative++;
            else if (!"absent".equals(activation)) falsePositive++;
        }
    }

    private void metrics(ObjectNode summary) {
        if (triggerAttempts > 0) {
            var triggers = summary.putObject("triggers").put("attempts", triggerAttempts).put("unknown", unknownTriggers)
                    .put("tp", truePositive).put("fp", falsePositive).put("fn", falseNegative);
            if (truePositive + falsePositive > 0)
                triggers.put("precision", (double) truePositive / (truePositive + falsePositive));
            if (truePositive + falseNegative > 0)
                triggers.put("recall", (double) truePositive / (truePositive + falseNegative));
            long denominator = 2L * truePositive + falsePositive + falseNegative;
            if (denominator > 0) triggers.put("f1", 2.0 * truePositive / denominator);
        }
        if (compared > 0) summary.put("paired_cases", paired);
        if (paired > 0) summary.put("pass_rate_delta", (double) difference / paired);
    }

    private void unique(JsonNode evidence) {
        require(runs.add(evidence.get("run_id").asText()));
        if (evidence.has("judge")) require(runs.add(evidence.at("/judge/run_id").asText()));
    }

    private void assemble(EvalRepository repository, EvalScope scope, ObjectNode job, JsonNode assembly,
            int total, ObjectNode report) {
        int next = 0;
        var parts = report.putArray("parts");
        for (var id : assembly.get("parts")) {
            require(id.asText().startsWith("part-"));
            var part = repository.getExperiment(scope, id.asText());
            require(part != null && "skill_agent".equals(part.path("runner").asText()));
            var batch = part.path("batch");
            require(assembly.get("id").equals(batch.get("id")) && batch.path("total").asInt() == total
                    && batch.path("offset").asInt(-1) == next && batch.path("count").asInt() > 0
                    && batch.get("count").asInt() == part.path("results").size());
            for (var field : job.properties()) require(field.getValue().equals(part.get(field.getKey())));
            for (String key : BOTH_OPTIONAL) require(job.has(key) == part.has(key));
            int before = passed;
            for (var row : part.get("results")) {
                count(row);
                for (var attempt : row.get("attempts")) for (var evidence : attempt) unique(evidence);
            }
            parts.addObject().put("id", id.asText()).put("offset", next)
                    .put("count", batch.get("count").asInt()).put("passed", passed - before);
            next += batch.get("count").asInt();
        }
        require(next == total);
    }

    private static final String[] BOTH_OPTIONAL = {"baseline_version_id", "judge_deployment_id"};

    private static void require(boolean value) {
        if (!value) throw new EvalApiException(400, "Invalid Skill execution report");
    }
}
