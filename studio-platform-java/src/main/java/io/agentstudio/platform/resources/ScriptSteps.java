package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.util.Set;

/** A run is the authority. Each sequential step is a distinct durable idempotency slot. */
public final class ScriptSteps {
    public static final int LIMIT = 6;
    private static final Set<String> ERRORS = Set.of("SCRIPT_ERROR", "FILE_NOT_FOUND", "SYNTAX_ERROR",
            "IMPORT_ERROR", "TYPE_ERROR", "VALUE_ERROR", "KEY_ERROR", "INDEX_ERROR", "NAME_ERROR",
            "ZERO_DIVISION", "PERMISSION_DENIED");

    private ScriptSteps() {}

    static void validate(JsonNode request) {
        boolean first = request.path("step").asInt(1) == 1;
        if (request.has("step") && (!request.get("step").isInt() || request.get("step").intValue() < 1
                        || request.get("step").intValue() > LIMIT)
                || !request.path("runId").equals(request.path("grantId"))
                || first != request.path("operationId").equals(request.path("grantId")))
            throw fail(400, "INVALID_PYTHON_EXECUTION");
    }

    private static String key(String run, int step) {
        return step == 1 ? run : run + ":" + step;
    }

    static SkillExecution.Receipt receipt(String actor, String scope, JsonNode request) throws Exception {
        String run = request.get("runId").textValue();
        String input = request.get("requestKey").textValue() + "/" + hash(PythonSandboxJob.signedSource(request));
        if (request.has("step"))
            input += "/" + request.get("operationId").textValue() + "/" + request.path("approvalId").asText("");
        return new SkillExecution.Receipt(actor, scope, key(run, request.path("step").asInt(1)), hash(input));
    }

    static boolean complete(JsonNode record) {
        return "succeeded".equals(record.path("status").textValue())
                || "script_failed".equals(record.path("status").textValue());
    }

    // The session and delivery are already locked. A changed UUID must never bypass a reserved slot.
    static void reserve(Connection c, SkillExecution.Receipt receipt, JsonNode request, ObjectNode pending)
            throws Exception {
        if (!request.has("step")) return;
        int step = request.get("step").intValue();
        String run = request.get("runId").textValue();
        for (int i = 1; i < step; i++) {
            var prior = SkillExecution.lookup(c, receipt.actor(), receipt.scope(), key(run, i), true);
            if (prior == null || prior.body().path("step").asInt() != i || !complete(prior.body())
                    || !run.equals(prior.body().path("runId").textValue())
                    || prior.body().path("operationId").equals(request.get("operationId"))
                    || request.has("approvalId") && prior.body().path("approvalId").equals(request.get("approvalId")))
                throw fail(409, "SCRIPT_STEP_CONFLICT");
        }
        pending.put("step", step).set("operationId", request.get("operationId"));
        if (request.has("approvalId")) pending.set("approvalId", request.get("approvalId"));
    }

    static ObjectNode failure(JsonNode spec, JsonNode result) {
        String code = result.path("error").asText("");
        if (!result.isObject() || result.size() != (result.has("line") ? 3 : 2)
                || !spec.path("executionId").isTextual() || !spec.get("executionId").equals(result.get("executionId"))
                || !ERRORS.contains(code) || result.has("line") && (!result.get("line").isInt()
                        || result.get("line").intValue() < 1 || result.get("line").intValue() > 16384))
            throw fail(502, "SKILL_NODE_REJECTED");
        var safe = JSON.createObjectNode().put("error", code);
        if (result.has("line")) safe.set("line", result.get("line"));
        return safe;
    }
}
