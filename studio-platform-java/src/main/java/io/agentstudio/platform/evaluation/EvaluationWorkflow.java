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
    private static final ContractValidator JUDGED = new ContractValidator(SCHEMA, "judged");
    private final EvaluationClient client;
    private final EvaluationReceipts receipts;
    private final EvaluationRuntime runtime;

    EvaluationWorkflow(EvaluationClient client, Resources resources, EvaluationRuntime runtime) {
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
            if (existing.has("code")) throw fail(422, existing.get("code").asText());
            throw fail(409, "EVALUATION_RESULT_UNKNOWN");
        }
        ObjectNode generated;
        try {
            generated = runtime.generate(actor, key, body);
        } catch (Failure failure) {
            String code = reason(failure);
            receipts.finish(request, digest, status(request, "failed").put("code", code));
            throw fail(unknown(code) ? 409 : 422, code);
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

    private JsonNode suite(Actor actor, JsonNode body) throws Exception {
        var data = fetch(actor, "/v1/suites/" + body.get("suite_id").asText());
        if (!data.path("id").equals(body.get("suite_id"))
                || !data.path("version_id").equals(body.get("suite_version_id")))
            throw fail(409, "EVALUATION_VERSION_CHANGED");
        var plan = data.path("evaluation_plan");
        if (!plan.isObject() || plan.path("seeds").isEmpty() || !plan.has("threshold")
                || !data.path("cases").isArray() || data.path("cases").isEmpty() || data.path("cases").size() > 50)
            throw fail(422, "EVALUATION_PLAN_REQUIRED");
        var ids = new HashSet<String>();
        var inputs = new HashMap<String,JsonNode>();
        for (var sample : data.get("cases")) {
            String id = sample.path("id").asText("");
            if (!(sample instanceof ObjectNode item) || !sample.path("id").isTextual()
                    || id.isBlank() || id.length() > 80 || !ids.add(id)
                    || !SAMPLE.valid(item.deepCopy().retain("input", "expected_text", "rubrics")))
                throw fail(422, "EVALUATION_INVALID_CASES");
            String input = sample.get("input").asText().strip().replaceAll("(?U)\\s+", " ");
            if (inputs.put(input, sample) != null) throw fail(422, "EVALUATION_INVALID_CASES");
        }
        for (var seed : plan.get("seeds")) {
            var item = inputs.remove(seed.path("input").asText("").strip().replaceAll("(?U)\\s+", " "));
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
        JsonNode suite = suite(actor, job);
        if (receipts.lookup(approval(actor, suite), approvalDigest(suite)) == null)
            throw fail(409, "EVALUATION_APPROVAL_REQUIRED");
        int count = suite.get("cases").size() * job.get("trials").asInt() * (job.has("baseline_version_id") ? 2 : 1);
        if (count != job.get("confirmed_run_count").asInt()) throw fail(409, "EVALUATION_COUNT_CHANGED");
        var experiment = runtime.prepare(actor, suite, job);
        existing = receipts.claim(request, digest);
        if (existing != null) return report(actor, existing);
        try {
            runtime.execute(() -> run(request, digest, suite, job, experiment));
        } catch (RejectedExecutionException busy) {
            receipts.finish(request, digest, status(request, "failed").put("code", "EVALUATION_BUSY"));
            throw fail(429, "EVALUATION_BUSY");
        }
        return new HttpApi.Result(202, status(request, "running"));
    }

    private void run(Key request, String digest, JsonNode suite, ObjectNode job, EvaluationRuntime.Experiment experiment) {
        ObjectNode result;
        try {
            var payload = job.deepCopy();
            payload.remove("confirmed_run_count");
            var observations = payload.putArray("observations");
            for (String side : List.of("candidate", "baseline")) {
                String field = side + "_version_id";
                if (!job.has(field)) continue;
                String version = job.get(field).asText();
                for (var sample : suite.get("cases")) {
                    for (int t = 0; t < job.get("trials").asInt(); t++) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                        String key = hash("evaluation/" + request.key() + "/" + observations.size());
                        var row = experiment.observe(version, sample, key);
                        observations.add(row.put("version_label", side)
                                .put("case_id", sample.get("id").asText()).put("trial_index", t));
                    }
                }
            }
            if (!JUDGED.valid(payload) || JSON.writeValueAsBytes(payload).length > client.maxRequestBytes())
                throw fail(422, "EVALUATION_INVALID_ANSWER");
            var response = client.forward("POST", URI.create("/v1/experiments/judged"),
                    request.actor().memberPrincipal(), payload, request.key(), null);
            if (response.status() >= 400 && response.status() < 500) throw fail(422, "EVALUATION_REPORT_REJECTED");
            if (response.status() != 201 || !(response.body() instanceof JsonNode report)
                    || !report.path("suite_version_id").equals(job.get("suite_version_id"))
                    || !report.path("id").asText("").matches("[A-Za-z0-9_-]{1,128}"))
                throw fail(409, "EVALUATION_RESULT_UNKNOWN");
            result = status(request, "completed").put("experiment_id", report.get("id").asText());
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
