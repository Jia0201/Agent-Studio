package io.agentstudio.platform.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;

import java.util.concurrent.Executor;

/** Only the platform may select model bindings or obtain execution evidence. */
public interface EvaluationRuntime extends Executor {
    ObjectNode generate(Accounts.Actor actor, String key, JsonNode request) throws Exception;

    /** Only independent cases run here. Never block a submit worker on its own queue. */
    default Executor caseExecutor() { return Runnable::run; }
    default int parallelism() { return 1; }

    @FunctionalInterface
    interface Experiment {
        ObjectNode observe(String version, JsonNode sample, String trialKey, String judgeConversationId) throws Exception;

        default ObjectNode observe(String version, JsonNode sample, String trialKey) throws Exception {
            return observe(version, sample, trialKey, null);
        }
    }

    default Experiment prepareSkill(Accounts.Actor actor, JsonNode suite, JsonNode job, String versionId)
            throws Exception {
        throw io.agentstudio.platform.persistence.Jdbc.fail(503, "EVALUATION_RUNTIME_UNAVAILABLE");
    }

    Experiment prepare(Accounts.Actor actor, JsonNode suite, JsonNode job) throws Exception;
}
