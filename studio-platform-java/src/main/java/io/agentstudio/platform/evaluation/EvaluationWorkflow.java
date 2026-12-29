package io.agentstudio.platform.evaluation;

import static io.agentstudio.platform.evaluation.EvaluationReceipts.status;
import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.evaluation.EvaluationReceipts.Key;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.net.URI;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

/** Platform owns user approvals, authorized target execution and private AgentScope calls.
 * The evaluation service owns immutable datasets, scoring, reviews and reports. */
final class EvaluationWorkflow {
    private static final String SCHEMA = "evaluation-agent.v1.schema.json";
    private static final ContractValidator GENERATION = new ContractValidator(SCHEMA, "generation");
    private static final ContractValidator SAMPLE = new ContractValidator(SCHEMA, "sample");
    private static final ContractValidator APPROVAL = new ContractValidator(SCHEMA, "approval");
    private static final ContractValidator JOB = new ContractValidator(SCHEMA);
    private static final ContractValidator CONTEXT = new ContractValidator(SCHEMA, "contextQueries");
    private final EvaluationClient client;
    private final EvaluationReceipts receipts;
    private final EvaluationRuntime runtime;
    private final EvaluationChecks checks;
    private static final ContractValidator SKILL_JOB = new ContractValidator(SCHEMA, "skillAgentJob");
    private static final ContractValidator TRIGGER = new ContractValidator(SCHEMA, "skillTrigger");
    private static final ContractValidator TASK = new ContractValidator(SCHEMA, "skillTask");
    private static final ContractValidator CHECK = new ContractValidator(SCHEMA, "checkJob");

    EvaluationWorkflow(EvaluationClient client, Resources resources, EvaluationRuntime runtime) {
        this(client, resources, runtime, null);
    }

    EvaluationWorkflow(EvaluationClient client, Resources resources, EvaluationRuntime runtime, EvaluationChecks checks) {
        this.checks = checks;
        this.client = client;
        this.receipts = new EvaluationReceipts(resources);
        this.runtime = runtime;
    }

    HttpApi.Result handle(Actor actor, String path, String key, ObjectNode body) throws Exception {
        actor.memberPrincipal();
        if (body != null && (key == null || !RequestFields.uuid(key).equals(key)))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        if (path.startsWith("/v1/approvals/")) {
            String version = path.substring("/v1/approvals/".length());
            return HttpApi.ok(JSON.createObjectNode().put("approved",
                    receipts.lookup(Key.of(actor, "approval", version), null) != null));
        }
        if (path.startsWith("/v1/jobs/")) {
            String id = RequestFields.uuid(path.substring("/v1/jobs/".length()));
            var job = receipts.lookup(Key.of(actor, "job", id), null);
            if (job == null) throw fail(404, "EVALUATION_JOB_NOT_FOUND");
            return report(actor, job);
        }
        if (path.equals("/v1/checks/jobs")) {
            if (checks == null || !(CHECK.valid(body) || SKILL_JOB.valid(body))) throw fail(400, "INVALID_EVALUATION_JOB");
            return start(actor, key, body);
        }
        if (path.equals("/v1/generations")) return generate(actor, key, body);
        if (path.equals("/v1/approvals")) {
            if (!APPROVAL.valid(body)) throw fail(400, "INVALID_EVALUATION_APPROVAL");
            var suite = suite(actor, body);
            receipts.claim(approval(actor, suite), approvalDigest(suite));
            return HttpApi.ok(JSON.createObjectNode().put("approved", true));
        }
        if (!path.equals("/v1/jobs") || !JOB.valid(body)
                || body.path("candidate_version_id").equals(body.path("baseline_version_id")))
            throw fail(400, "INVALID_EVALUATION_JOB");
        return start(actor, key, body);
    }

    private HttpApi.Result generate(Actor actor, String key, ObjectNode body) throws Exception {
        if (!GENERATION.valid(body)) throw fail(400, "INVALID_EVALUATION_GENERATION");
        int total = 0;
        for (var material : body.path("materials")) total += length(material.get("content"));
        if (total > 24000) throw fail(413, "EVALUATION_INPUT_LIMIT");
        for (var seed : body.path("seeds")) {
            total += length(seed.get("input")) + length(seed.get("expected_text"));
            for (var rule : seed.path("rubrics")) total += length(rule);
        }
        if (total > 48000) throw fail(413, "EVALUATION_INPUT_LIMIT");
        Key request = Key.of(actor, "generation", key);
        String digest = hash(body.toString());
        var existing = receipts.claim(request, digest);
        if (existing != null) {
            if (existing.has("items")) return HttpApi.ok(existing);
            if (existing.has("code")) throw generationFailure(existing.get("code").asText());
            throw fail(409, "EVALUATION_RESULT_UNKNOWN");
        }
        ObjectNode generated;
        try {
            generated = runtime.generate(actor, key, body);
        } catch (Failure failure) {
            String code = failure.status == 409 && generationConflict(failure.getMessage())
                    ? failure.getMessage() : reason(failure);
            receipts.finish(request, digest, status(request, "failed").put("code", code));
            throw generationFailure(code);
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(409, "EVALUATION_RESULT_UNKNOWN");
        }
        receipts.finish(request, digest, generated);
        return HttpApi.ok(generated);
    }

    private static int length(JsonNode node) {
        String s = node.asText();
        return s.codePointCount(0, s.length());
    }

    private static Key approval(Actor actor, JsonNode suite) throws Exception {
        return Key.of(actor, "approval", suite.get("version_id").asText());
    }

    private static String approvalDigest(JsonNode suite) throws Exception {
        return hash(suite.get("id").asText() + "/" + suite.get("version_id").asText());
    }

    private static List<String> conversation(JsonNode item) {
        var key = new java.util.ArrayList<String>();
        for (var previous : item.path("context_queries"))
            key.add(previous.asText().strip().replaceAll("(?U)\\s+", " "));
        key.add(item.path("input").asText("").strip().replaceAll("(?U)\\s+", " "));
        return key;
    }

    private JsonNode suite(Actor actor, JsonNode body) throws Exception {
        var data = fetch(actor, "/v1/suites/" + body.get("suite_id").asText());
        if (!data.path("id").equals(body.get("suite_id"))
                || !data.path("version_id").equals(body.get("suite_version_id")))
            throw fail(409, "EVALUATION_VERSION_CHANGED");
        var plan = data.path("evaluation_plan");
        if (!plan.isObject() || plan.path("seeds").isEmpty() || !plan.has("threshold")
                || !data.path("cases").isArray() || data.path("cases").isEmpty())
            throw fail(422, "EVALUATION_PLAN_REQUIRED");
        var ids = new HashSet<String>();
        var inputs = new HashMap<List<String>,JsonNode>();
        for (var sample : data.get("cases")) {
            String id = sample.path("id").asText("");
            if (!(sample instanceof ObjectNode item) || !sample.path("id").isTextual()
                    || sample.has("context_queries") && !CONTEXT.valid(sample.get("context_queries"))
                    || id.isBlank() || id.length() > 80 || !ids.add(id)
                    || !SAMPLE.valid(item.deepCopy().retain("input", "expected_text", "rubrics")))
                throw fail(422, "EVALUATION_INVALID_CASES");
            if (inputs.put(conversation(sample), sample) != null) throw fail(422, "EVALUATION_INVALID_CASES");
        }
        for (var seed : plan.get("seeds")) {
            var item = inputs.remove(conversation(seed));
            if (item == null) throw fail(422, "EVALUATION_INVALID_CASES");
            for (String field : List.of("id", "input", "expected_text", "rubrics")) {
                if (seed.has(field) && !seed.get(field).equals(item.get(field)))
                    throw fail(422, "EVALUATION_INVALID_CASES");
            }
        }
        return data;
    }

    private HttpApi.Result start(Actor actor, String key, ObjectNode job) throws Exception {
        var request = Key.of(actor, "job", key);
        String digest = hash(job.toString());
        ObjectNode existing = receipts.lookup(request, digest);
        if (existing != null) return report(actor, existing);
        if (job.has("kind")) {
            String kind = job.get("kind").asText();
            if ("skill_agent".equals(kind)) {
                var raw = fetch(actor, "/v1/skills/suites/" + job.get("suite_id").asText());
                var samples = skillCases(raw, job);
                return dispatch(request, digest, samples, job, checks.prepareSkill(actor, raw, job, runtime));
            }
            boolean skill = "skill".equals(kind);
            var raw = fetch(actor, (skill ? "/v1/skills/suites/" : "/v1/suites/") + job.get("suite_id").asText());
            JsonNode cases = raw.path(skill ? "benchmark_cases" : "cases");
            if (!raw.path("id").equals(job.get("suite_id")) || !raw.path("revision").equals(job.get("revision"))
                    || !cases.isArray() || cases.isEmpty() || cases.size() != job.get("confirmed_run_count").asInt())
                throw fail(409, "EVALUATION_COUNT_CHANGED");
            var ids = new HashSet<String>();
            for (var row : cases)
                if (!row.path("id").asText().matches("[A-Za-z0-9_.:-]{1,128}") || !ids.add(row.get("id").asText()))
                    throw fail(422, "EVALUATION_INVALID_CASES");
            var prepared = checks.prepare(actor, raw, kind);
            return dispatch(request, digest, cases, job, prepared);
        }
        JsonNode suite = suite(actor, job);
        if (receipts.lookup(approval(actor, suite), approvalDigest(suite)) == null)
            throw fail(409, "EVALUATION_APPROVAL_REQUIRED");
        long copies = job.get("trials").asLong() * (job.has("baseline_version_id") ? 2 : 1);
        long count = suite.get("cases").size() * copies;
        long turns = count;
        for (var sample : suite.get("cases")) {
            int prior = sample.path("context_queries").size();
            if (prior > 0 && !job.has("context_mode")) throw fail(409, "EVALUATION_COUNT_CHANGED");
            if ("continue".equals(job.path("context_mode").asText())) turns += prior * copies;
        }
        if (count != job.get("confirmed_run_count").asLong()
                || turns != job.path("confirmed_turn_count").asLong(count)) throw fail(409, "EVALUATION_COUNT_CHANGED");
        var experiment = runtime.prepare(actor, suite, job);
        return dispatch(request, digest, suite.get("cases"), job, experiment);
    }

    static JsonNode skillCases(JsonNode suite, JsonNode job) {
        if (!suite.path("id").equals(job.get("suite_id")) || !suite.path("revision").equals(job.get("revision")))
            throw fail(409, "EVALUATION_VERSION_CHANGED");
        var triggers = suite.path("trigger_queries");
        var tasks = suite.path("benchmark_cases");
        if (!triggers.isArray() || !tasks.isArray() || (triggers.isEmpty() && tasks.isEmpty()))
            throw fail(422, "EVALUATION_INVALID_CASES");
        if (job.path("candidate_version_id").equals(job.path("baseline_version_id"))
                || tasks.isEmpty() && job.has("baseline_version_id")
                || tasks.isEmpty() == job.has("judge_deployment_id"))
            throw fail(400, "INVALID_EVALUATION_JOB");
        long count = (triggers.size() + (job.has("baseline_version_id") ? 2L : 1L) * tasks.size()) * job.get("trials").asLong();
        if (count != job.get("confirmed_run_count").asLong()) throw fail(409, "EVALUATION_COUNT_CHANGED");
        var samples = JSON.createArrayNode();
        for (var rows : List.of(triggers, tasks)) {
            var validator = rows == triggers ? TRIGGER : TASK;
            var ids = new HashSet<String>();
            for (var row : rows) {
                if (!validator.valid(row) || !ids.add(row.path("id").asText())) throw fail(422, "EVALUATION_INVALID_CASES");
                samples.add(row);
            }
        }
        return samples;
    }

    private HttpApi.Result dispatch(Key request, String digest, JsonNode cases, ObjectNode job,
            EvaluationRuntime.Experiment experiment) throws Exception {
        var existing = receipts.claim(request, digest);
        if (existing != null) return report(request.actor(), existing);
        try {
            runtime.execute(() -> run(request, digest, cases, job, experiment));
        } catch (RejectedExecutionException busy) {
            receipts.finish(request, digest, status(request, "failed").put("code", "EVALUATION_BUSY"));
            throw fail(429, "EVALUATION_BUSY");
        }
        return new HttpApi.Result(202, status(request, "running"));
    }

    private void run(Key request, String digest, JsonNode cases, ObjectNode job, EvaluationRuntime.Experiment experiment) {
        ObjectNode result;
        try {
            int total = cases.size();
            var batch = new EvaluationBatch(client, runtime, request, job, experiment, total);
            String report = batch.run(cases,
                    completed -> receipts.progress(request, digest, completed, total));
            result = status(request, "completed").put("experiment_id", report)
                    .put("completed_cases", total).put("total_cases", total);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            String code = failure instanceof Failure f ? reason(f) : "EVALUATION_RESULT_UNKNOWN";
            result = status(request, unknown(code) ? "unknown" : "failed").put("code", code);
        }
        try {
            receipts.finish(request, digest, result);
        } catch (Exception persistenceUnknown) {
            // Preserve the durable claim. Never invoke either agent or submit the report again.
            throw new IllegalStateException("EVALUATION_RESULT_UNKNOWN");
        }
    }

    private static Failure generationFailure(String code) {
        if ("EVALUATION_RUNTIME_UNAVAILABLE".equals(code)) return fail(503, code);
        return fail(unknown(code) || generationConflict(code) ? 409 : 422, code);
    }

    private static boolean generationConflict(String code) {
        return "BUILDER_OPERATION_IN_PROGRESS".equals(code) || "BUILDER_DEFINITION_MISMATCH".equals(code);
    }

    private static boolean unknown(String code) {
        return code.endsWith("_UNKNOWN");
    }

    private static String reason(Failure e) {
        String code = e.getMessage();
        if (e.status == 504 || code == null || unknown(code)) return "EVALUATION_RESULT_UNKNOWN";
        if (code.startsWith("EVALUATION_") && code.matches("[A-Z_]{1,80}")) return code;
        if (code.startsWith("BUILDER_")) return "EVALUATION_AGENT_FAILED";
        return "EVALUATION_TARGET_FAILED";
    }

    private HttpApi.Result report(Actor actor, ObjectNode job) throws Exception {
        if (job.has("experiment_id")) {
            String id = job.remove("experiment_id").asText();
            var report = fetch(actor, "/v1/experiments/" + id);
            if (!id.equals(report.path("id").asText())) throw fail(502, "EVALUATION_UNAVAILABLE");
            job.set("experiment", report);
        }
        return HttpApi.ok(job);
    }

    private JsonNode fetch(Actor actor, String path) throws Exception {
        var response = client.forward("GET", URI.create(path), actor.memberPrincipal(), null, null, null);
        if (response.status() == 404) throw fail(404, "EVALUATION_NOT_FOUND");
        if (response.status() != 200 || !(response.body() instanceof JsonNode data))
            throw fail(503, "EVALUATION_UNAVAILABLE");
        return data;
    }
}
