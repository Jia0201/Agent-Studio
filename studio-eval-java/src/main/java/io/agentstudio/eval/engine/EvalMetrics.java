package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.persistence.entity.EvalHumanReviewEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Core evaluation statistics: pass@k (Chen et al.), pass^k (Anthropic Agent Evals),
 * CJK+Latin ROUGE-1 F1, baseline diff, and human calibration (Exact Agreement & Cohen's Kappa).
 */
public final class EvalMetrics {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9_]+|[\\u4e00-\\u9fff]");

    private EvalMetrics() {}

    public static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    /** Unbiased pass@k estimator: 1 - C(n - c, k) / C(n, k). */
    public static double passAtK(int n, int c, int k) {
        if (n <= 0 || k <= 0) return 0.0;
        int effK = Math.min(k, n);
        if (c <= 0) return 0.0;
        if (n - c < effK) return 1.0;
        double failProb = 1.0;
        for (int i = 0; i < effK; i++) {
            failProb *= (double) (n - c - i) / (double) (n - i);
        }
        return round4(Math.max(0.0, Math.min(1.0, 1.0 - failProb)));
    }

    /** Anthropic pass^k consistency metric: (c / n)^k. */
    public static double passPowerK(int n, int c, int k) {
        if (n <= 0 || k <= 0) return 0.0;
        int effK = Math.min(k, n);
        double p = (double) Math.max(0, Math.min(c, n)) / (double) n;
        return round4(Math.pow(p, effK));
    }

    public static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<String> tokens = new ArrayList<>();
        Matcher m = TOKEN_PATTERN.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            tokens.add(m.group());
        }
        return tokens;
    }

    public static double rouge1F1(String reference, String candidate) {
        List<String> refTokens = tokenize(reference);
        List<String> candTokens = tokenize(candidate);
        if (refTokens.isEmpty() && candTokens.isEmpty()) return 1.0;
        if (refTokens.isEmpty() || candTokens.isEmpty()) return 0.0;

        Map<String, Integer> refCounts = new HashMap<>();
        for (String t : refTokens) refCounts.merge(t, 1, Integer::sum);
        Map<String, Integer> candCounts = new HashMap<>();
        for (String t : candTokens) candCounts.merge(t, 1, Integer::sum);

        int overlap = 0;
        for (var entry : refCounts.entrySet()) {
            overlap += Math.min(entry.getValue(), candCounts.getOrDefault(entry.getKey(), 0));
        }
        if (overlap == 0) return 0.0;
        double precision = (double) overlap / candTokens.size();
        double recall = (double) overlap / refTokens.size();
        return round4(2.0 * precision * recall / (precision + recall));
    }

    public static ObjectNode computeHumanAgreement(List<EvalHumanReviewEntity> reviews) {
        ObjectNode out = JSON.createObjectNode();
        int n = 0;
        int agree = 0;
        int hPass = 0;
        int mPass = 0;
        for (EvalHumanReviewEntity r : reviews) {
            if (r.getModelPassed() == null) continue;
            n++;
            boolean hp = r.getPassed() != null && r.getPassed() == 1;
            boolean mp = r.getModelPassed() == 1;
            if (hp == mp) agree++;
            if (hp) hPass++;
            if (mp) mPass++;
        }
        out.put("count", n);
        if (n == 0) {
            out.putNull("exact_agreement");
            out.putNull("cohens_kappa");
            return out;
        }
        double po = (double) agree / n;
        out.put("exact_agreement", round4(po));
        // A single shared category gives chance agreement of 1, so kappa is undefined.
        if ((hPass == 0 && mPass == 0) || (hPass == n && mPass == n)) {
            out.putNull("cohens_kappa");
            return out;
        }
        double phYes = (double) hPass / n;
        double pmYes = (double) mPass / n;
        double pe = phYes * pmYes + (1.0 - phYes) * (1.0 - pmYes);
        out.put("cohens_kappa", round4((po - pe) / (1.0 - pe)));
        return out;
    }

    public static ObjectNode computeBaselineComparison(
            List<ObjectNode> candidateCaseStats, List<ObjectNode> baselineCaseStats) {
        Map<String, ObjectNode> baseByCase = new HashMap<>();
        for (ObjectNode b : baselineCaseStats) {
            baseByCase.put(b.path("case_id").asText(), b);
        }
        int improved = 0;
        int regressed = 0;
        int unchanged = 0;
        double candScoreSum = 0.0;
        double baseScoreSum = 0.0;
        double candPassSum = 0.0;
        double basePassSum = 0.0;
        int matched = 0;

        for (ObjectNode c : candidateCaseStats) {
            String cid = c.path("case_id").asText();
            ObjectNode b = baseByCase.get(cid);
            if (b == null) continue;
            matched++;
            double cs = c.path("avg_score").asDouble(0.0);
            double bs = b.path("avg_score").asDouble(0.0);
            double cp = c.path("pass_rate").asDouble(0.0);
            double bp = b.path("pass_rate").asDouble(0.0);
            candScoreSum += cs;
            baseScoreSum += bs;
            candPassSum += cp;
            basePassSum += bp;
            double delta = cs - bs;
            if (delta >= 0.02 || cp - bp >= 0.05) {
                improved++;
            } else if (delta <= -0.02 || cp - bp <= -0.05) {
                regressed++;
            } else {
                unchanged++;
            }
        }
        int denom = Math.max(1, matched);
        double candAvg = round4(candScoreSum / denom);
        double baseAvg = round4(baseScoreSum / denom);
        double candPass = round4(candPassSum / denom);
        double basePass = round4(basePassSum / denom);
        double scoreDelta = round4(candAvg - baseAvg);
        double passDelta = round4(candPass - basePass);

        boolean gatePass = regressed == 0 && scoreDelta >= -0.01 && passDelta >= -0.01;
        ObjectNode cmp = JSON.createObjectNode();
        cmp.put("candidate_avg_score", candAvg);
        cmp.put("baseline_avg_score", baseAvg);
        cmp.put("score_delta", scoreDelta);
        cmp.put("candidate_pass_rate", candPass);
        cmp.put("baseline_pass_rate", basePass);
        cmp.put("pass_rate_delta", passDelta);
        cmp.put("improved", improved);
        cmp.put("regressed", regressed);
        cmp.put("unchanged", unchanged);
        cmp.put("release_gate", gatePass ? "pass" : "review_required");
        return cmp;
    }
}
