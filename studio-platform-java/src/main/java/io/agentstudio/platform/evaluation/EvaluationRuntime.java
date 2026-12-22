package io.agentstudio.platform.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;

import java.util.concurrent.Executor;

/** Only the platform may select model bindings or obtain execution evidence. */
public interface EvaluationRuntime extends Executor {
    ObjectNode generate(Accounts.Actor actor, String key, JsonNode request) throws Exception;

    @FunctionalInterface
    interface Experiment {
        ObjectNode observe(String version, JsonNode sample, String trialKey) throws Exception;
    }

    Experiment prepare(Accounts.Actor actor, JsonNode suite, JsonNode job) throws Exception;
}
