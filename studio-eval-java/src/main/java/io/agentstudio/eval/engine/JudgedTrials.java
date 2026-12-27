package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.eval.error.EvalApiException;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/** Observations for exactly one immutable suite version, supplied by the authenticated platform. */
final class JudgedTrials {
    private static final ContractValidator CONTRACT =
            new ContractValidator("evaluation-agent.v1.schema.json", "judged");

    private record Key(String version, String caseId, int index) {}

    private final Map<Key, JsonNode> observations = new HashMap<>();

    static String suiteVersion(ObjectNode request) {
        require(CONTRACT.valid(request));
        require(!request.get("candidate_version_id").equals(request.get("baseline_version_id")));
        return request.get("suite_version_id").textValue();
    }

    JudgedTrials(ObjectNode request, ObjectNode suite) {
        require(suite.path("id").equals(request.get("suite_id"))
                && suite.path("version_id").equals(request.get("suite_version_id")));
        var threshold = suite.at("/evaluation_plan/threshold");
        require(threshold.isNumber());
        boolean compare = request.has("baseline_version_id");
        int trials = request.get("trials").intValue();
        var cases = new HashMap<String, JsonNode>();
        for (JsonNode item : suite.path("cases")) {
            require(item.path("id").isTextual() && cases.putIfAbsent(item.get("id").textValue(), item) == null);
        }
        // Exact cardinality plus membership and uniqueness guarantees complete coverage in any order.
        require(request.get("observations").size() == cases.size() * trials * (compare ? 2 : 1));
        var runs = new HashSet<String>();
        for (JsonNode item : request.get("observations")) {
            String version = item.get("version_label").textValue();
            String caseId = item.get("case_id").textValue();
            int index = item.get("trial_index").intValue();
            require(compare || "candidate".equals(version));
            require(cases.containsKey(caseId) && index < trials);
            require(observations.putIfAbsent(new Key(version, caseId, index), item) == null);
            var transcript = item.get("transcript");
            var judge = item.get("judge");
            var expected = cases.get(caseId).path("context_queries");
            var turns = transcript.path("context_turns");
            require(turns.size() == ("continue".equals(request.path("context_mode").asText()) ? expected.size() : 0));
            for (int t = 0; t < turns.size(); t++) {
                require(expected.get(t).equals(turns.get(t).get("input")));
                require(runs.add(turns.get(t).path("run_id").asText()));
            }
            require(Double.isFinite(transcript.get("latency_ms").doubleValue())
                    && (!transcript.has("total_tokens") || transcript.get("total_tokens").canConvertToInt())
                    && (!transcript.has("cost_usd") || Double.isFinite(transcript.get("cost_usd").doubleValue())));
            require(judge.get("threshold").decimalValue().compareTo(threshold.decimalValue()) == 0);
            require(runs.add(transcript.get("run_id").textValue()) && runs.add(judge.get("run_id").textValue()));
        }
    }

    JsonNode get(String version, String caseId, int index) {
        return observations.get(new Key(version, caseId, index));
    }

    private static void require(boolean condition) {
        if (!condition) throw new EvalApiException(400, "Invalid or incomplete judged experiment");
    }
}
