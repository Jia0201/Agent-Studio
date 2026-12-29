package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.persistence.EvalRepository;

import java.util.List;

/** Static checks and read-only access to historical Skill simulations. */
public final class SkillEvalEngine {
    private final EvalRepository repository;

    public SkillEvalEngine(EvalRepository repository) {
        this.repository = repository;
    }

    public ObjectNode auditSkill(JsonNode skill) {
        return SkillStaticAuditor.audit(skill);
    }

    public List<ObjectNode> history(EvalScope scope, String suiteId, int limit) {
        return repository.listSkillRuns(scope, suiteId, limit).stream()
                .map(SkillEvalEngine::historicalReport)
                .toList();
    }

    public ObjectNode historicalRun(EvalScope scope, String runId) {
        var run = repository.getSkillRun(scope, runId);
        if (run == null) throw new EvalApiException(404, "Skill evaluation run not found");
        return historicalReport(run);
    }

    // Keep original evidence and revision, but never treat a simulated score as a release decision.
    private static ObjectNode historicalReport(ObjectNode run) {
        return run.deepCopy().put("runner", "legacy_simulation").put("release_gate", "review_required");
    }
}
