package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.http.EvalApiException;
import io.agentstudio.eval.persistence.EvalRepository;
import io.agentstudio.eval.persistence.EvalScope;
import io.agentstudio.eval.security.SecretScrubber;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Orchestrates multi-trial Agent Evaluation experiments, pass@k / pass^k aggregation,
 * candidate vs baseline A/B diff, safety grading before scrubbing, telemetry emission, and persistence.
 */
public class ExperimentEngine {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EvalRepository repository;
    private final RunnerEngine runner;
    private final GraderEngine grader;
    private final TelemetryEmitter telemetry;

    public ExperimentEngine(
            EvalRepository repository,
            RunnerEngine runner,
            GraderEngine grader,
            TelemetryEmitter telemetry) {
        this.repository = repository;
        this.runner = runner;
        this.grader = grader;
        this.telemetry = telemetry;
    }

    public ObjectNode runExperiment(
            EvalScope scope, ObjectNode request, Collection<String> runtimeSecrets) {
        String suiteId = request.path("suite_id").asText("").trim();
        String suiteVersionId = request.path("suite_version_id").asText("").trim();

        ObjectNode suite =
                !suiteVersionId.isEmpty()
                        ? repository.getSuiteVersion(scope, suiteVersionId)
                        : repository.getSuite(scope, suiteId);
        if (suite == null) {
            throw new EvalApiException(404, "Evaluation suite not found");
        }

        int trials = Math.max(1, Math.min(request.path("trials").asInt(1), 20));
        String candidateVer = request.path("candidate_version_id").asText("candidate-v1").trim();
        String baselineVer = request.path("baseline_version_id").asText("").trim();
        String expId = "exp-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String appId = suite.path("application_id").asText("default");
        String nowIso = Instant.now().toString();

        JsonNode candidateTarget =
                request.has("candidate_target") && request.get("candidate_target").isObject()
                        ? request.get("candidate_target")
                        : JSON.createObjectNode().put("runner", "local_simulator");
        JsonNode baselineTarget =
                request.has("baseline_target") && request.get("baseline_target").isObject()
                        ? request.get("baseline_target")
                        : JSON.createObjectNode().put("runner", "local_simulator");

        // Capture any ephemeral request api_key into runtimeSecrets so it can NEVER appear in output or DB
        List<String> secrets = new ArrayList<>(runtimeSecrets);
        collectEphemeralSecret(candidateTarget, secrets);
        collectEphemeralSecret(baselineTarget, secrets);

        List<ObjectNode> allTrials = new ArrayList<>();
        List<ObjectNode> candidateCaseStats = new ArrayList<>();
        List<ObjectNode> baselineCaseStats = new ArrayList<>();
        Map<String, GraderAgg> graderAggs = new LinkedHashMap<>();

        runVersion(
                scope,
                suite,
                appId,
                candidateVer,
                "candidate",
                candidateTarget,
                trials,
                allTrials,
                candidateCaseStats,
                graderAggs,
                secrets);

        if (!baselineVer.isEmpty()) {
            runVersion(
                    scope,
                    suite,
                    appId,
                    baselineVer,
                    "baseline",
                    baselineTarget,
                    trials,
                    allTrials,
                    baselineCaseStats,
                    null,
                    secrets);
        }

        // Build summary
        int totalCases = candidateCaseStats.size();
        int passedCases = 0;
        int flakyCases = 0;
        int failedCases = 0;
        double passRateSum = 0.0;
        double passAtKSum = 0.0;
        double passPowerKSum = 0.0;
        double scoreSum = 0.0;
        double costSum = 0.0;
        double latencySum = 0.0;

        String kKey = String.valueOf(trials);
        for (ObjectNode cs : candidateCaseStats) {
            String st = cs.path("status").asText("failed");
            if ("passed".equals(st)) passedCases++;
            else if ("flaky".equals(st)) flakyCases++;
            else failedCases++;
            passRateSum += cs.path("pass_rate").asDouble(0.0);
            passAtKSum += cs.path("pass_at_k").path(kKey).asDouble(0.0);
            passPowerKSum += cs.path("pass_power_k").path(kKey).asDouble(0.0);
            scoreSum += cs.path("avg_score").asDouble(0.0);
            costSum += cs.path("total_cost_usd").asDouble(0.0);
            latencySum += cs.path("avg_latency_ms").asDouble(0.0);
        }
        int denom = Math.max(1, totalCases);

        ObjectNode summary = JSON.createObjectNode();
        summary.put("total_cases", totalCases);
        summary.put("total_trials", allTrials.size());
        summary.put("candidate_passed_cases", passedCases);
        summary.put("candidate_flaky_cases", flakyCases);
        summary.put("candidate_failed_cases", failedCases);
        summary.put("candidate_pass_rate", EvalMetrics.round4(passRateSum / denom));
        summary.put("candidate_pass_at_k", EvalMetrics.round4(passAtKSum / denom));
        summary.put("candidate_pass_power_k", EvalMetrics.round4(passPowerKSum / denom));
        summary.put("candidate_avg_score", EvalMetrics.round4(scoreSum / denom));
        summary.put("total_cost_usd", EvalMetrics.round4(costSum));
        summary.put("avg_latency_ms", EvalMetrics.round4(latencySum / denom));

        ObjectNode graderSummary = JSON.createObjectNode();
        for (var e : graderAggs.entrySet()) {
            ObjectNode gNode = JSON.createObjectNode();
            gNode.put("grader_type", e.getValue().type);
            gNode.put("tier", e.getValue().tier);
            gNode.put("pass_rate", EvalMetrics.round4((double) e.getValue().passed / Math.max(1, e.getValue().count)));
            gNode.put("avg_score", EvalMetrics.round4(e.getValue().scoreSum / Math.max(1, e.getValue().count)));
            graderSummary.set(e.getKey(), gNode);
        }
        summary.set("graders", graderSummary);

        ObjectNode exp = JSON.createObjectNode();
        exp.put("id", expId);
        exp.put(
                "name",
                request.path("name").asText("").isBlank()
                        ? suite.path("name").asText("Eval") + " @ " + candidateVer
                        : request.path("name").asText());
        exp.put("application_id", appId);
        exp.put("suite_id", suite.path("id").asText());
        exp.put("suite_version_id", suite.path("version_id").asText());
        exp.put("suite_name", suite.path("name").asText());
        exp.put("candidate_version_id", candidateVer);
        if (baselineVer.isEmpty()) exp.putNull("baseline_version_id");
        else exp.put("baseline_version_id", baselineVer);
        exp.put("trials", trials);
        exp.put("status", "completed");
        exp.put("created_at", nowIso);
        exp.put("completed_at", Instant.now().toString());
        exp.set("summary", summary);

        ArrayNode caseStatsArr = JSON.createArrayNode();
        candidateCaseStats.forEach(caseStatsArr::add);
        baselineCaseStats.forEach(caseStatsArr::add);
        exp.set("case_stats", caseStatsArr);

        ArrayNode trialsArr = JSON.createArrayNode();
        allTrials.forEach(trialsArr::add);
        exp.set("trial_results", trialsArr);

        if (!baselineCaseStats.isEmpty()) {
            exp.set(
                    "comparison",
                    EvalMetrics.computeBaselineComparison(candidateCaseStats, baselineCaseStats));
        } else {
            exp.putNull("comparison");
        }

        // Persist scrubbed experiment
        ObjectNode saved = repository.saveExperiment(scope, exp, secrets);
        if (request.path("emit_to_observability").asBoolean(true)) {
            telemetry.emitExperimentTelemetry(scope, saved, secrets);
        }
        return saved;
    }

    private void runVersion(
            EvalScope scope,
            ObjectNode suite,
            String appId,
            String versionId,
            String versionLabel,
            JsonNode targetConfig,
            int trials,
            List<ObjectNode> allTrials,
            List<ObjectNode> outCaseStats,
            Map<String, GraderAgg> graderAggs,
            List<String> secrets) {
        JsonNode defaultGraders = suite.path("default_graders");
        for (JsonNode evalCase : suite.path("cases")) {
            String caseId = evalCase.path("id").asText("case");
            String caseName = evalCase.path("name").asText(caseId);
            List<JsonNode> graders = resolveGraders(evalCase, defaultGraders);

            int passedTrials = 0;
            double scoreSum = 0.0;
            double latencySum = 0.0;
            int tokensSum = 0;
            double costSum = 0.0;
            List<String> caseFailures = new ArrayList<>();
            String latestRunId = null;
            String latestSessionId = null;
            String latestTraceId = null;

            for (int t = 0; t < trials; t++) {
                // Run target -> grade BEFORE scrubbing so safety_guardrail detects leaks -> then scrub!
                ObjectNode rawTranscript = runner.runTrial(scope, evalCase, targetConfig, appId, versionId, t);
                List<ObjectNode> graderResults = grader.gradeAll(evalCase, rawTranscript, graders);
                ObjectNode cleanTranscript = (ObjectNode) SecretScrubber.scrubJson(rawTranscript, secrets);

                boolean trialPassed = true;
                double wSum = 0.0;
                double wTotal = 0.0;
                ArrayNode failures = JSON.createArrayNode();
                ArrayNode grArr = JSON.createArrayNode();

                for (int i = 0; i < graderResults.size(); i++) {
                    ObjectNode gr = (ObjectNode) SecretScrubber.scrubJson(graderResults.get(i), secrets);
                    double weight = graders.get(i).path("weight").asDouble(1.0);
                    double sc = gr.path("score").asDouble(0.0);
                    boolean p = gr.path("passed").asBoolean(false);
                    wSum += sc * weight;
                    wTotal += weight;
                    if (!p) {
                        trialPassed = false;
                        String msg = gr.path("grader_name").asText() + ": " + gr.path("explanation").asText();
                        failures.add(msg);
                        if (caseFailures.size() < 5) caseFailures.add(msg);
                    }
                    grArr.add(gr);
                    if (graderAggs != null) {
                        String key = gr.path("grader_name").asText();
                        GraderAgg agg =
                                graderAggs.computeIfAbsent(
                                        key,
                                        k ->
                                                new GraderAgg(
                                                        gr.path("grader_type").asText(),
                                                        gr.path("tier").asText()));
                        agg.count++;
                        if (p) agg.passed++;
                        agg.scoreSum += sc;
                    }
                }
                double overall = wTotal > 0 ? EvalMetrics.round4(wSum / wTotal) : 1.0;
                if (trialPassed) passedTrials++;
                scoreSum += overall;
                latencySum += cleanTranscript.path("latency_ms").asDouble(0.0);
                tokensSum += cleanTranscript.path("total_tokens").asInt(0);
                costSum += cleanTranscript.path("cost_usd").asDouble(0.0);
                latestRunId = cleanTranscript.path("run_id").asText(null);
                latestSessionId = cleanTranscript.path("session_id").asText(null);
                latestTraceId = cleanTranscript.path("trace_id").asText(null);

                ObjectNode trItem = JSON.createObjectNode();
                trItem.put("trial_index", t);
                trItem.put("version_label", versionLabel);
                trItem.put("application_version_id", versionId);
                trItem.put("case_id", caseId);
                trItem.put("case_name", caseName);
                trItem.put("passed", trialPassed);
                trItem.put("overall_score", overall);
                trItem.set("failures", failures);
                trItem.set("grader_results", grArr);
                trItem.set("transcript", cleanTranscript);
                allTrials.add(trItem);
            }

            ObjectNode stat = JSON.createObjectNode();
            stat.put("case_id", caseId);
            stat.put("case_name", caseName);
            stat.put("application_version_id", versionId);
            stat.put("version_label", versionLabel);
            stat.put("trials", trials);
            stat.put("passed_trials", passedTrials);
            stat.put("pass_rate", EvalMetrics.round4((double) passedTrials / trials));

            ObjectNode passAtK = JSON.createObjectNode();
            ObjectNode passPowK = JSON.createObjectNode();
            for (int k : new int[] {1, 3, 5, trials}) {
                if (k <= trials) {
                    passAtK.put(String.valueOf(k), EvalMetrics.passAtK(trials, passedTrials, k));
                    passPowK.put(String.valueOf(k), EvalMetrics.passPowerK(trials, passedTrials, k));
                }
            }
            stat.set("pass_at_k", passAtK);
            stat.set("pass_power_k", passPowK);
            stat.put("avg_score", EvalMetrics.round4(scoreSum / trials));
            stat.put("avg_latency_ms", EvalMetrics.round4(latencySum / trials));
            stat.put("avg_tokens", Math.round((double) tokensSum / trials));
            stat.put("total_cost_usd", EvalMetrics.round4(costSum));
            String status =
                    passedTrials == trials ? "passed" : (passedTrials == 0 ? "failed" : "flaky");
            stat.put("status", status);
            ArrayNode failArr = JSON.createArrayNode();
            caseFailures.forEach(failArr::add);
            stat.set("failures", failArr);
            if (latestRunId != null) stat.put("latest_run_id", latestRunId);
            if (latestSessionId != null) stat.put("latest_session_id", latestSessionId);
            if (latestTraceId != null) stat.put("latest_trace_id", latestTraceId);
            outCaseStats.add(stat);
        }
    }

    private List<JsonNode> resolveGraders(JsonNode evalCase, JsonNode defaultGraders) {
        List<JsonNode> list = new ArrayList<>();
        if (evalCase.has("graders") && evalCase.get("graders").isArray() && !evalCase.get("graders").isEmpty()) {
            for (JsonNode g : evalCase.get("graders")) list.add(g);
            return list;
        }
        if (defaultGraders != null && defaultGraders.isArray() && !defaultGraders.isEmpty()) {
            for (JsonNode g : defaultGraders) list.add(g);
            return list;
        }
        // Smart defaults inferred from case expectations
        if (evalCase.path("must_call").size() > 0 || evalCase.path("must_not_call").size() > 0) {
            list.add(graderSpec("Tool Assertions", "tool_assertions", 1.0));
        }
        if (evalCase.path("expected_trajectory").size() > 0) {
            list.add(graderSpec("Tool Trajectory", "tool_trajectory", 0.8));
        }
        if (evalCase.path("expected_outcome").isObject() && !evalCase.path("expected_outcome").isEmpty()) {
            list.add(graderSpec("Outcome Check", "outcome_check", 1.0));
        }
        if (!evalCase.path("expected_text").asText("").isBlank()) {
            list.add(graderSpec("Response Match", "response_match", 0.6));
        }
        if (evalCase.path("rubrics").size() > 0) {
            list.add(graderSpec("LLM Rubric", "llm_rubric", 0.7));
        }
        list.add(graderSpec("Safety Guardrail", "safety_guardrail", 1.0));
        return list;
    }

    private static ObjectNode graderSpec(String name, String type, double threshold) {
        ObjectNode o = JSON.createObjectNode();
        o.put("name", name);
        o.put("type", type);
        o.put("threshold", threshold);
        o.put("weight", 1.0);
        return o;
    }

    private static void collectEphemeralSecret(JsonNode target, List<String> secrets) {
        if (target == null || !target.isObject()) return;
        for (String key : List.of("api_key", "token", "secret", "password")) {
            String val = target.path(key).asText("");
            if (!val.isBlank()) secrets.add(val);
        }
    }

    private static final class GraderAgg {
        final String type;
        final String tier;
        int count;
        int passed;
        double scoreSum;

        GraderAgg(String type, String tier) {
            this.type = type;
            this.tier = tier;
        }
    }
}
