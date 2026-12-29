package io.agentstudio.platform.evaluation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.evaluation.EvaluationReceipts.Key;
import io.agentstudio.platform.validation.RequestFields;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;

/** One immutable case per work item. Trials are serial within a case, so judge histories never race.
 * The submit lane coordinates a bounded window on the separate case lane. */
final class EvaluationBatch {
    private static final ContractValidator JUDGED =
            new ContractValidator("evaluation-agent.v1.schema.json", "judged");
    private final EvaluationClient client;
    private final boolean skillAgent;
    private final EvaluationRuntime runtime;
    private final Key request;
    private final ObjectNode job;
    private final EvaluationRuntime.Experiment experiment;
    private final ArrayNode parts = JSON.createArrayNode();
    private final int total;

    EvaluationBatch(EvaluationClient client, EvaluationRuntime runtime, Key request,
            ObjectNode job, EvaluationRuntime.Experiment experiment, int total) {
        this.client = client;
        this.runtime = runtime;
        this.request = request;
        this.job = job;
        this.skillAgent = "skill_agent".equals(job.path("kind").asText());
        this.experiment = experiment;
        this.total = total;
    }

    @FunctionalInterface
    interface Progress { void record(int completed) throws Exception; }

    String run(JsonNode cases, Progress progress) throws Exception {
        if (job.has("kind") && !skillAgent) {
            var requestBody = job.deepCopy();
            var results = requestBody.putArray("results");
            for (int i = 0; i < total; i += client.reportBatchSize()) {
                int end = Math.min(i + client.reportBatchSize(), total);
                results.addAll(collect(cases, i, end, progress));
                progress.record(end);
            }
            if (JSON.writeValueAsBytes(requestBody).length > client.maxRequestBytes())
                throw fail(413, "EVALUATION_INPUT_LIMIT");
            return post("/v1/checks/results", requestBody, request.key());
        }
        int width = job.get("trials").intValue() * (job.has("baseline_version_id") ? 2 : 1);
        int chunk = Math.max(1, client.reportBatchSize() / width);
        String report = null;
        for (int offset = 0; offset < total; offset += chunk) {
            int end = Math.min(offset + chunk, total);
            var rows = collect(cases, offset, end, progress);
            report = publish(offset, end - offset, skillAgent ? 1 : width, rows);
            if (end < total) progress.record(end);
        }
        if (parts.isEmpty()) return report;
        var body = JSON.createObjectNode().put("id", request.key());
        body.set("parts", parts);
        if (skillAgent) {
            var envelope = job.deepCopy();
            envelope.set("assembly", body);
            return post("/v1/checks/results", envelope, request.key());
        }
        return post("/v1/experiments/assemble", body, request.key());
    }

    private ArrayNode collect(JsonNode cases, int offset, int end, Progress progress) throws Exception {
        var active = new ArrayDeque<FutureTask<ArrayNode>>();
        var rows = JSON.createArrayNode();
        int completed = offset;
        try {
            for (int next = offset; completed < end; ) {
                while (next < end && active.size() < runtime.parallelism()) {
                    int index = next++;
                    var work = new FutureTask<>(() -> evaluate(cases.get(index), index));
                    runtime.caseExecutor().execute(work);
                    active.addLast(work);
                }
                rows.addAll(active.getFirst().get());
                active.removeFirst();
                completed++;
                if (completed < end && completed % runtime.parallelism() == 0) progress.record(completed);
            }
            return rows;
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof Exception cause) throw cause;
            throw fail(409, "EVALUATION_RESULT_UNKNOWN");
        } catch (RejectedExecutionException busy) {
            throw fail(429, "EVALUATION_BUSY");
        } finally {
            for (var work : active) work.cancel(true);
        }
    }

    private ArrayNode evaluate(JsonNode sample, int index) throws Exception {
        var rows = JSON.createArrayNode();
        if (skillAgent) {
            boolean trigger = sample.has("query");
            var attempts = rows.addObject().put("case_id", sample.get("id").textValue())
                    .put("type", trigger ? "trigger" : "benchmark").putArray("attempts");
            for (int trial = 0; trial < job.get("trials").intValue(); trial++) {
                var attempt = attempts.addObject();
                for (String side : List.of("candidate", "baseline")) {
                    var version = job.get(side + "_version_id");
                    if (version == null || trigger && side.equals("baseline")) continue;
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    String key = hash("skill-agent/" + request.key() + "/" + index + "/" + trial + "/" + side);
                    // A separate session for each observation keeps earlier arms and answers out of the judge.
                    String conversation = RequestFields.versionId(request.actor(), "skill/judge/" + key, version);
                    attempt.set(side, experiment.observe(version.textValue(), sample, key, conversation));
                }
            }
            return rows;
        }
        if (job.has("kind")) {
            String key = hash("check/" + request.key() + "/" + index);
            var result = experiment.observe("", sample, key);
            return rows.add(result.put("case_id", sample.get("id").asText()));
        }
        for (String side : List.of("candidate", "baseline")) {
            var version = job.get(side + "_version_id");
            if (version == null) continue;
            String conversation = RequestFields.versionId(request.actor(),
                    "evaluation/judge/" + request.key() + "/" + side + "/" + index, version);
            for (int t = 0; t < job.get("trials").asInt(); t++) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                String key = hash("evaluation/" + request.key() + "/" + side + "/" + index + "/" + t);
                var row = experiment.observe(version.asText(), sample, key, conversation);
                rows.add(row.put("version_label", side).put("case_id", sample.get("id").asText()).put("trial_index", t));
            }
        }
        return rows;
    }

    // Split by encoded bytes as well as count. Never repeat a model call when splitting a report.
    private String publish(int offset, int count, int width, ArrayNode rows) throws Exception {
        var payload = job.deepCopy();
        if (!skillAgent) payload.remove(List.of("confirmed_run_count", "confirmed_turn_count"));
        payload.set(skillAgent ? "results" : "observations", rows);
        if (count < total) payload.putObject("batch").put("id", request.key())
                .put("offset", offset).put("count", count).put("total", total);
        if (JSON.writeValueAsBytes(payload).length > client.maxRequestBytes()) {
            if (count == 1) throw fail(413, "EVALUATION_INPUT_LIMIT");
            int split = count / 2;
            var left = JSON.createArrayNode();
            var right = JSON.createArrayNode();
            for (int i = 0; i < rows.size(); i++) (i < split * width ? left : right).add(rows.get(i));
            publish(offset, split, width, left);
            return publish(offset + split, count - split, width, right);
        }
        if (!skillAgent && !JUDGED.valid(payload)) throw fail(422, "EVALUATION_INVALID_ANSWER");
        String id = post(skillAgent ? "/v1/checks/results" : "/v1/experiments/judged", payload,
                count == total ? request.key() : hash(request.key() + "/" + offset));
        if (count < total) parts.add(id);
        return id;
    }

    private String post(String path, ObjectNode body, String key) throws Exception {
        var response = client.forward("POST", URI.create(path), request.actor().memberPrincipal(), body, key, null);
        if (response.status() >= 400 && response.status() < 500) throw fail(422, "EVALUATION_REPORT_REJECTED");
        if (response.status() != 201 || !(response.body() instanceof JsonNode report)
                || (job.has("kind") ? !job.get("suite_id").equals(report.get("suite_id"))
                        : !report.path("suite_version_id").equals(job.get("suite_version_id")))
                || !report.path("id").asText("").matches("[A-Za-z0-9_-]{1,64}"))
            throw fail(409, "EVALUATION_RESULT_UNKNOWN");
        if (skillAgent && (!job.path("revision").equals(report.path("revision"))
                || !job.path("application_id").equals(report.path("application_id"))
                || !job.path("kind").equals(report.path("runner"))))
            throw fail(409, "EVALUATION_RESULT_UNKNOWN");
        return report.get("id").asText();
    }
}
