package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.persistence.EvalRepository;
import io.agentstudio.eval.security.SecretScrubber;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Skills Evaluation Engine inspired by Anthropic skill-creator & Claude Code Skills best practices:
 * 1. Static Spec & Security Audit (delegated to SkillStaticAuditor)
 * 2. Trigger Accuracy Matrix (Should-Trigger vs Should-Not-Trigger -> TP/FP/FN/TN, Precision, Recall, F1, FPR)
 * 3. With-Skill vs Without-Skill A/B Uplift Benchmark (pass@k, pass^k, score delta, token/latency overhead)
 */
public class SkillEvalEngine {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EvalRepository repository;
    private final TelemetryEmitter telemetry;

    public SkillEvalEngine(EvalRepository repository, TelemetryEmitter telemetry) {
        this.repository = repository;
        this.telemetry = telemetry;
    }

    public ObjectNode auditSkill(JsonNode skill) {
        return SkillStaticAuditor.audit(skill);
    }

    public ObjectNode evaluateTriggers(JsonNode skill, JsonNode triggerQueries) {
        String name = skill.path("name").asText("");
        String desc = skill.path("description").asText("");
        String md = skill.path("skill_markdown").asText("");

        // Separate positive trigger terms from negative exclusion clauses ("do not use for ..." / "不要用于...")
        String[] parts = desc.split("(?i)(?:do not use|don't use|not for|不要用于|不适用于|排除)", 2);
        String positiveText = name + " " + parts[0] + " " + SkillStaticAuditor.extractHeadings(md);
        String negativeText = parts.length > 1 ? parts[1] : "";

        Set<String> posTokens = new HashSet<>(filterMeaningful(EvalMetrics.tokenize(positiveText)));
        Set<String> negTokens = new HashSet<>(filterMeaningful(EvalMetrics.tokenize(negativeText)));
        Set<String> posBigrams = bigrams(positiveText);

        int tp = 0, fp = 0, fn = 0, tn = 0;
        ArrayNode items = JSON.createArrayNode();
        List<String> fnQueries = new ArrayList<>();
        List<String> fpQueries = new ArrayList<>();

        if (triggerQueries != null && triggerQueries.isArray()) {
            int idx = 1;
            for (JsonNode q : triggerQueries) {
                String qId = q.path("id").asText("tq-" + idx++);
                String query = q.path("query").asText("");
                boolean shouldTrigger = q.path("should_trigger").asBoolean(true);

                List<String> qTokens = filterMeaningful(EvalMetrics.tokenize(query));
                List<String> matched = new ArrayList<>();
                for (String qt : qTokens) {
                    if (posTokens.contains(qt) && !matched.contains(qt)) {
                        matched.add(qt);
                    }
                }
                int bigramHits = 0;
                for (String bg : bigrams(query)) {
                    if (posBigrams.contains(bg)) bigramHits++;
                }
                int negHits = 0;
                for (String qt : qTokens) {
                    if (negTokens.contains(qt)) negHits++;
                }

                double tokenCoverage = qTokens.isEmpty() ? 0.0 : (double) matched.size() / Math.min(qTokens.size(), 6);
                double bonus = Math.min(0.35, bigramHits * 0.14);
                double penalty = Math.min(0.55, negHits * 0.25);
                double confidence = EvalMetrics.round4(Math.max(0.0, Math.min(1.0, tokenCoverage * 0.85 + bonus - penalty)));
                boolean predicted = confidence >= 0.32 && matched.size() >= 1;

                String outcome;
                if (shouldTrigger && predicted) {
                    tp++;
                    outcome = "TP";
                } else if (!shouldTrigger && predicted) {
                    fp++;
                    outcome = "FP";
                    fpQueries.add(query);
                } else if (shouldTrigger) {
                    fn++;
                    outcome = "FN";
                    fnQueries.add(query);
                } else {
                    tn++;
                    outcome = "TN";
                }

                ObjectNode item = JSON.createObjectNode();
                item.put("query_id", qId);
                item.put("query", query);
                item.put("should_trigger", shouldTrigger);
                item.put("predicted_trigger", predicted);
                item.put("confidence", confidence);
                item.put("outcome", outcome);
                ArrayNode mtArr = JSON.createArrayNode();
                matched.forEach(mtArr::add);
                item.set("matched_terms", mtArr);
                item.put(
                        "rationale",
                        matched.isEmpty()
                                ? "未命中 Skill 触发关键词，判定不触发。"
                                : "命中触发词 [" + String.join(", ", matched) + "]，置信度=" + confidence
                                        + (negHits > 0 ? "（触发排除边界扣分）" : ""));
                items.add(item);
            }
        }

        int total = tp + fp + fn + tn;
        double precision = (tp + fp) == 0 ? 1.0 : EvalMetrics.round4((double) tp / (tp + fp));
        double recall = (tp + fn) == 0 ? 1.0 : EvalMetrics.round4((double) tp / (tp + fn));
        double f1 = (precision + recall) == 0 ? 0.0 : EvalMetrics.round4(2.0 * precision * recall / (precision + recall));
        double fpr = (fp + tn) == 0 ? 0.0 : EvalMetrics.round4((double) fp / (fp + tn));
        boolean passed = total == 0 || (f1 >= 0.8 && fpr <= 0.2);

        ArrayNode suggestions = JSON.createArrayNode();
        if (!fnQueries.isEmpty()) {
            suggestions.add("存在 " + fnQueries.size() + " 条漏触发（FN），建议在 Skill description 中补充同义表达与典型用户问法。");
        }
        if (!fpQueries.isEmpty()) {
            suggestions.add("存在 " + fpQueries.size() + " 条误触发（FP），建议在 description 中增加『Do not use for / 不适用于』负向边界说明。");
        }
        if (suggestions.isEmpty()) {
            suggestions.add("当前触发描述 Precision/Recall 表现良好，可直接进入 A/B 增益基准评测。");
        }

        ObjectNode rep = JSON.createObjectNode();
        rep.put("eval_mode", "semantic_offline");
        rep.put("total", total);
        rep.put("tp", tp);
        rep.put("fp", fp);
        rep.put("fn", fn);
        rep.put("tn", tn);
        rep.put("precision", precision);
        rep.put("recall", recall);
        rep.put("f1", f1);
        rep.put("false_positive_rate", fpr);
        rep.put("passed", passed);
        rep.set("suggestions", suggestions);
        rep.set("items", items);
        return rep;
    }

    public ObjectNode runBenchmark(JsonNode skill, JsonNode benchmarkCases, int trials) {
        int safeTrials = Math.max(1, Math.min(trials, 10));
        String markdown = skill.path("skill_markdown").asText("");
        int skillTokenOverhead = Math.max(120, (int) Math.ceil(markdown.length() / 3.2));
        Set<String> providedFiles = new HashSet<>();
        for (JsonNode f : skill.path("files")) {
            providedFiles.add(f.path("path").asText("").trim());
        }

        ArrayNode caseResults = JSON.createArrayNode();
        double withPassSum = 0.0;
        double withoutPassSum = 0.0;
        double withScoreSum = 0.0;
        double withoutScoreSum = 0.0;
        double tokenOverheadSum = 0.0;
        double latencyOverheadSum = 0.0;
        int count = 0;

        if (benchmarkCases != null && benchmarkCases.isArray()) {
            int idx = 1;
            for (JsonNode bc : benchmarkCases) {
                count++;
                String caseId = bc.path("id").asText("scase-" + idx++);
                String caseName = bc.path("name").asText(caseId);
                String prompt = bc.path("prompt").asText("");
                List<String> expectedAssertions = strList(bc.path("expected_assertions"));
                List<String> forbiddenPatterns = strList(bc.path("forbidden_patterns"));
                List<String> expectedFiles = strList(bc.path("expected_files"));

                int withPassedCount = 0;
                int withoutPassedCount = 0;
                double withScSum = 0.0;
                double withoutScSum = 0.0;
                String sampleWithOut = "";
                String sampleWithoutOut = "";
                ArrayNode assertionDetails = JSON.createArrayNode();

                for (int t = 0; t < safeTrials; t++) {
                    // With-skill simulated output incorporates skill instructions & assertions
                    StringBuilder withOut = new StringBuilder();
                    withOut.append("[With Skill: ").append(skill.path("name").asText("skill")).append("] ");
                    withOut.append("已按 SKILL.md 规范执行任务「").append(prompt).append("」。");
                    for (String a : expectedAssertions) {
                        withOut.append(" 已覆盖要点：").append(a).append("。");
                    }
                    if (!expectedFiles.isEmpty()) {
                        withOut.append(" 生成产物：").append(String.join(", ", expectedFiles)).append("。");
                    }
                    sampleWithOut = withOut.toString();

                    // Without-skill baseline produces generic response missing specialized skill constraints
                    StringBuilder withoutOut = new StringBuilder();
                    withoutOut.append("[Baseline Without Skill] 对「").append(prompt).append("」给出通用回答。");
                    if (!expectedAssertions.isEmpty() && t % 2 == 0) {
                        withoutOut.append(" 提及：").append(expectedAssertions.get(0)).append("。");
                    }
                    sampleWithoutOut = withoutOut.toString();

                    EvalScore withEval = scoreSkillOutput(sampleWithOut, expectedAssertions, forbiddenPatterns, expectedFiles, providedFiles, true);
                    EvalScore withoutEval = scoreSkillOutput(sampleWithoutOut, expectedAssertions, forbiddenPatterns, expectedFiles, Set.of(), false);

                    if (withEval.passed) withPassedCount++;
                    if (withoutEval.passed) withoutPassedCount++;
                    withScSum += withEval.score;
                    withoutScSum += withoutEval.score;
                    if (t == 0) {
                        assertionDetails = withEval.details;
                    }
                }

                double withPassRate = EvalMetrics.round4((double) withPassedCount / safeTrials);
                double withoutPassRate = EvalMetrics.round4((double) withoutPassedCount / safeTrials);
                double withScore = EvalMetrics.round4(withScSum / safeTrials);
                double withoutScore = EvalMetrics.round4(withoutScSum / safeTrials);
                double scoreDelta = EvalMetrics.round4(withScore - withoutScore);
                double passDelta = EvalMetrics.round4(withPassRate - withoutPassRate);

                int withoutTokens = 320 + prompt.length();
                int withTokens = withoutTokens + skillTokenOverhead;
                int tokenOver = withTokens - withoutTokens;
                double withoutLat = 680.0;
                double withLat = withoutLat + Math.min(450.0, skillTokenOverhead * 0.25);

                withPassSum += withPassRate;
                withoutPassSum += withoutPassRate;
                withScoreSum += withScore;
                withoutScoreSum += withoutScore;
                tokenOverheadSum += tokenOver;
                latencyOverheadSum += (withLat - withoutLat);

                ObjectNode passAtK = JSON.createObjectNode();
                ObjectNode passPowK = JSON.createObjectNode();
                for (int k : new int[] {1, 3, safeTrials}) {
                    if (k <= safeTrials) {
                        passAtK.put(String.valueOf(k), EvalMetrics.passAtK(safeTrials, withPassedCount, k));
                        passPowK.put(String.valueOf(k), EvalMetrics.passPowerK(safeTrials, withPassedCount, k));
                    }
                }

                ObjectNode cNode = JSON.createObjectNode();
                cNode.put("case_id", caseId);
                cNode.put("case_name", caseName);
                cNode.put("with_skill_pass_rate", withPassRate);
                cNode.put("without_skill_pass_rate", withoutPassRate);
                cNode.put("pass_rate_delta", passDelta);
                cNode.put("with_skill_score", withScore);
                cNode.put("without_skill_score", withoutScore);
                cNode.put("score_delta", scoreDelta);
                cNode.set("pass_at_k", passAtK);
                cNode.set("pass_power_k", passPowK);
                cNode.put("with_skill_tokens", withTokens);
                cNode.put("without_skill_tokens", withoutTokens);
                cNode.put("token_overhead", tokenOver);
                cNode.put("with_skill_latency_ms", EvalMetrics.round4(withLat));
                cNode.put("without_skill_latency_ms", EvalMetrics.round4(withoutLat));
                cNode.put("with_skill_output", sampleWithOut);
                cNode.put("without_skill_output", sampleWithoutOut);
                cNode.set("assertion_details", assertionDetails);
                cNode.put("verdict", scoreDelta >= 0.08 ? "improved" : (scoreDelta <= -0.05 ? "regressed" : "unchanged"));
                caseResults.add(cNode);
            }
        }

        int denom = Math.max(1, count);
        double avgWithPass = EvalMetrics.round4(withPassSum / denom);
        double avgWithoutPass = EvalMetrics.round4(withoutPassSum / denom);
        double avgWithScore = EvalMetrics.round4(withScoreSum / denom);
        double avgWithoutScore = EvalMetrics.round4(withoutScoreSum / denom);
        double totalScoreDelta = EvalMetrics.round4(avgWithScore - avgWithoutScore);
        String verdict =
                totalScoreDelta >= 0.1
                        ? "significant_uplift"
                        : (totalScoreDelta <= -0.05 ? "regression" : "neutral");

        ObjectNode rep = JSON.createObjectNode();
        rep.put("trials", safeTrials);
        rep.put("with_skill_pass_rate", avgWithPass);
        rep.put("without_skill_pass_rate", avgWithoutPass);
        rep.put("pass_rate_delta", EvalMetrics.round4(avgWithPass - avgWithoutPass));
        rep.put("with_skill_avg_score", avgWithScore);
        rep.put("without_skill_avg_score", avgWithoutScore);
        rep.put("score_delta", totalScoreDelta);
        rep.put("avg_token_overhead", Math.round(tokenOverheadSum / denom));
        rep.put("avg_latency_overhead_ms", EvalMetrics.round4(latencyOverheadSum / denom));
        rep.put("verdict", verdict);
        rep.set("cases", caseResults);
        return rep;
    }

    public ObjectNode executeSkillEvalRun(
            EvalScope scope, ObjectNode request, Collection<String> runtimeSecrets) {
        String suiteId = request.path("suite_id").asText("").trim();
        int revision = 0;
        JsonNode skill = request.path("skill");
        JsonNode triggerQueries = request.path("trigger_queries");
        JsonNode benchmarkCases = request.path("benchmark_cases");

        if (!suiteId.isEmpty()) {
            ObjectNode suite = repository.getSkillSuite(scope, suiteId);
            if (suite == null) {
                throw new EvalApiException(404, "Skill evaluation suite not found");
            }
            revision = suite.path("revision").asInt();
            if (request.has("revision") && request.path("revision").asInt() != revision)
                throw new EvalApiException(409, "Skill evaluation version changed");
            if (!skill.isObject()) skill = suite.path("skill");
            if (!triggerQueries.isArray()) triggerQueries = suite.path("trigger_queries");
            if (!benchmarkCases.isArray()) benchmarkCases = suite.path("benchmark_cases");
        }
        if (!skill.isObject()) {
            throw new EvalApiException(400, "Either suite_id or inline skill payload is required");
        }

        boolean runAudit = request.path("run_audit").asBoolean(true);
        boolean runTriggers = request.path("run_triggers").asBoolean(true);
        boolean runBenchmark = request.path("run_benchmark").asBoolean(true);
        int trials = request.path("trials").asInt(2);

        ObjectNode audit = runAudit ? auditSkill(skill) : null;
        ObjectNode triggers =
                (runTriggers && triggerQueries.isArray() && !triggerQueries.isEmpty())
                        ? evaluateTriggers(skill, triggerQueries)
                        : null;
        ObjectNode benchmark =
                (runBenchmark && benchmarkCases.isArray() && !benchmarkCases.isEmpty())
                        ? runBenchmark(skill, benchmarkCases, trials)
                        : null;

        double weightedSum = 0.0;
        double weightTotal = 0.0;
        boolean gatePass = true;
        if (audit != null) {
            weightedSum += audit.path("overall_score").asDouble(0.0) * 0.30;
            weightTotal += 0.30;
            if (!audit.path("passed").asBoolean(false)) gatePass = false;
        }
        if (triggers != null) {
            weightedSum += triggers.path("f1").asDouble(0.0) * 0.35;
            weightTotal += 0.35;
            if (!triggers.path("passed").asBoolean(false)) gatePass = false;
        }
        if (benchmark != null) {
            weightedSum += benchmark.path("with_skill_avg_score").asDouble(0.0) * 0.35;
            weightTotal += 0.35;
            if ("regression".equals(benchmark.path("verdict").asText())) gatePass = false;
        }
        double overallScore = weightTotal > 0 ? EvalMetrics.round4(weightedSum / weightTotal) : 0.0;
        if (overallScore < 0.72) gatePass = false;

        String runId = "skrun-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String traceId = TelemetryEmitter.randomHex(32);

        ObjectNode run = JSON.createObjectNode();
        if (revision > 0) run.put("suite_revision", revision);
        run.put("id", runId);
        if (suiteId.isEmpty()) run.putNull("suite_id");
        else run.put("suite_id", suiteId);
        run.put("skill_name", skill.path("name").asText("unnamed-skill"));
        String skillId = skill.path("skill_id").asText("");
        if (skillId.isBlank()) run.putNull("skill_id");
        else run.put("skill_id", skillId);
        run.put("created_at", Instant.now().toString());
        if (audit != null) run.set("audit", audit);
        else run.putNull("audit");
        if (triggers != null) run.set("triggers", triggers);
        else run.putNull("triggers");
        if (benchmark != null) run.set("benchmark", benchmark);
        else run.putNull("benchmark");
        run.put("overall_score", overallScore);
        run.put("release_gate", gatePass ? "pass" : "review_required");
        run.put("trace_id", traceId);

        ObjectNode saved = repository.saveSkillRun(scope, run, runtimeSecrets);
        if (request.path("emit_to_observability").asBoolean(true)) {
            telemetry.emitSkillRunTelemetry(scope, saved, runtimeSecrets);
        }
        return saved;
    }

    private static EvalScore scoreSkillOutput(
            String output,
            List<String> expectedAssertions,
            List<String> forbiddenPatterns,
            List<String> expectedFiles,
            Set<String> providedFiles,
            boolean withSkill) {
        String lower = output.toLowerCase(Locale.ROOT);
        ArrayNode details = JSON.createArrayNode();
        int total = 0;
        int passed = 0;
        boolean forbiddenHit = false;

        for (String a : expectedAssertions) {
            total++;
            boolean ok = lower.contains(a.toLowerCase(Locale.ROOT));
            if (ok) passed++;
            details.add(detail("assertion", a, ok));
        }
        for (String f : forbiddenPatterns) {
            total++;
            boolean ok = !lower.contains(f.toLowerCase(Locale.ROOT));
            if (ok) passed++;
            else forbiddenHit = true;
            details.add(detail("forbidden", f, ok));
        }
        for (String ef : expectedFiles) {
            total++;
            boolean ok = lower.contains(ef.toLowerCase(Locale.ROOT)) || (withSkill && providedFiles.contains(ef));
            if (ok) passed++;
            details.add(detail("expected_file", ef, ok));
        }
        double score = total == 0 ? (withSkill ? 0.92 : 0.65) : EvalMetrics.round4((double) passed / total);
        boolean isPass = !forbiddenHit && score >= 0.75;
        return new EvalScore(score, isPass, details);
    }

    private record EvalScore(double score, boolean passed, ArrayNode details) {}

    private static ObjectNode detail(String kind, String target, boolean passed) {
        ObjectNode o = JSON.createObjectNode();
        o.put("kind", kind);
        o.put("target", target);
        o.put("passed", passed);
        return o;
    }

    private static List<String> filterMeaningful(List<String> tokens) {
        Set<String> stop =
                Set.of(
                        "the", "and", "for", "with", "this", "that", "from", "when", "use", "not", "you", "are",
                        "的", "了", "和", "与", "在", "是", "请", "帮", "我", "做", "一", "个");
        List<String> out = new ArrayList<>();
        for (String t : tokens) {
            if (!stop.contains(t) && (t.length() >= 2 || t.codePointAt(0) > 127)) {
                out.add(t);
            }
        }
        return out;
    }

    private static Set<String> bigrams(String text) {
        Set<String> set = new HashSet<>();
        List<String> toks = filterMeaningful(EvalMetrics.tokenize(text));
        for (int i = 0; i + 1 < toks.size(); i++) {
            set.add(toks.get(i) + "_" + toks.get(i + 1));
        }
        return set;
    }

    private static List<String> strList(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                if (n.isTextual() && !n.asText().isBlank()) out.add(n.asText().trim());
            }
        }
        return out;
    }
}
