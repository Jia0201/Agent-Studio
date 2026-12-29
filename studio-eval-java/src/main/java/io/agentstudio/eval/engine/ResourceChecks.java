package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.persistence.EvalRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.UUID;

/** Knowledge datasets use the existing immutable suite store with a reserved, non-Agent owner.
 * Script and retrieval evidence is accepted only on an authenticated internal route. */
public final class ResourceChecks {
    private static final ContractValidator KNOWLEDGE = new ContractValidator("evaluation-agent.v1.schema.json", "knowledgeSuite");
    private static final ContractValidator CHECK = new ContractValidator("evaluation-agent.v1.schema.json", "checkJob");

    private ResourceChecks() {}

    public static ObjectNode knowledge(ObjectNode input) {
        if (!KNOWLEDGE.valid(input)) throw new EvalApiException(400, "Invalid knowledge dataset");
        input.put("application_id", "knowledge:" + input.remove("base_id").asText());
        return input;
    }

    public static ObjectNode save(EvalRepository repository, EvalScope scope, ObjectNode request,
            Collection<String> secrets) {
        if ("skill_agent".equals(request.path("kind").asText()))
            return SkillAgentReports.save(repository, scope, request, secrets);
        var results = request.remove("results");
        if (!CHECK.valid(request) || results == null || !results.isArray())
            throw new EvalApiException(400, "Invalid check report");
        String id = request.get("suite_id").textValue();
        boolean skill = "skill".equals(request.get("kind").textValue());
        var suite = skill ? repository.getSkillSuite(scope, id) : repository.getSuite(scope, id);
        if (suite == null || !request.get("revision").equals(suite.get("revision")))
            throw new EvalApiException(409, "Evaluation version changed");
        if (!skill && !suite.path("application_id").asText().startsWith("knowledge:"))
            throw new EvalApiException(400, "Invalid knowledge dataset");
        var cases = suite.path(skill ? "benchmark_cases" : "cases");
        if (cases.size() != results.size() || cases.size() != request.get("confirmed_run_count").asInt())
            throw new EvalApiException(400, "Incomplete evaluation");
        int passed = 0;
        for (int i = 0; i < results.size(); i++) {
            JsonNode result = results.get(i);
            if (!result.path("passed").isBoolean() || !result.path("case_id").equals(cases.get(i).get("id")))
                throw new EvalApiException(400, "Invalid evaluation case");
            if (result.get("passed").booleanValue()) passed++;
        }
        String version = skill ? "revision-" + suite.path("revision").asText() : suite.get("version_id").textValue();
        String owner = skill ? "skill:" + suite.at("/skill/skill_id").asText() : suite.path("application_id").asText();
        String now = Instant.now().toString();
        request.put("application_id", owner).put("suite_version_id", version)
                .put("id", "check-" + UUID.randomUUID()).put("name", suite.path("name").asText())
                .put("runner", skill ? "skill_sandbox" : "knowledge_search").put("status", "completed")
                .put("created_at", now).put("completed_at", now).put("release_gate", passed == results.size() ? "pass" : "review_required");
        request.set("results", results);
        request.putObject("summary").put("total_cases", results.size()).put("candidate_passed_cases", passed)
                .put("candidate_failed_cases", results.size()-passed).put("candidate_pass_rate", (double) passed / results.size());
        return repository.saveExperiment(scope, request, secrets);
    }
}
