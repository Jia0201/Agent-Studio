package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.persistence.Jdbc.one;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.evaluation.EvaluationRuntime;
import io.agentstudio.platform.execution.BuilderRuntime;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.validation.RequestFields;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Two private, tool-free AgentScope roles. The target only receives the question. */
public final class EvaluationAgent implements EvaluationRuntime {
    public static final String NAME = "评测助手";
    public static final String SEED_NAME = "种子问题生成助手";
    public static final String VERSION = "1.0";

    private static final ContractValidator GENERATED = new ContractValidator("evaluation-agent.v1.schema.json", "generated");
    private static final ContractValidator VERDICT = new ContractValidator("evaluation-agent.v1.schema.json", "verdict");
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)-----BEGIN [A-Z ]*PRIVATE KEY-----|\\b(?:sk-|gh[pousr]_)[a-z0-9_-]{16,}"
            + "|\\bbearer\\s+[a-z0-9._~+/-]{12,}|(?:api[-_ ]?key|access[-_ ]?token|client[-_ ]?secret|password|密码|密钥)"
            + "[\"']?\\s*[=:：]\\s*[\"']?[^\\s\"',}{]{6,}");
    private final AgentTestingApi tests;
    private final boolean sandboxRequired;
    private final EvaluationConfiguration evaluation;

    public EvaluationAgent(AgentTestingApi tests, boolean sandboxRequired) {
        this(tests, sandboxRequired, EvaluationConfiguration.from(Map.of()));
    }

    public EvaluationAgent(AgentTestingApi tests, boolean sandboxRequired, EvaluationConfiguration evaluation) {
        this.evaluation = evaluation;
        this.tests = tests;
        this.sandboxRequired = sandboxRequired;
    }

    @Override
    public void execute(Runnable job) {
        tests.dispatch.execute(job);
    }

    private BuilderRuntime.EvaluationTurn role(Accounts.Actor actor, String model, boolean seed) throws Exception {
        if (tests.execution == null || sandboxRequired && !tests.execution.isolatedSessions())
            throw fail(503, "EVALUATION_RUNTIME_UNAVAILABLE");
        var catalog = BuilderCatalog.modelsOnly(tests.resources, actor);
        if (catalog.availableModel(model, JSON.createObjectNode().put("runtime", "agentscope")) == null)
            throw fail(422, "EVALUATION_MODEL_UNAVAILABLE");
        return tests.execution.builderRuntime(tests.resources)
                .evaluation(actor, model, evaluation, seed);
    }

    static void checkContent(JsonNode node) {
        if (node.isContainerNode()) {
            node.forEach(EvaluationAgent::checkContent);
        } else if (node.isTextual()) {
            String s = node.textValue();
            if (s.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(s)
                    || SENSITIVE.matcher(s).find()) throw fail(422, "EVALUATION_SENSITIVE_CONTENT");
        }
    }

    static ObjectNode parse(String text, ContractValidator contract) {
        if (text != null && text.length() <= 160_000) {
            JsonNode data;
            try {
                data = JSON.readerFor(JsonNode.class).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(text);
            } catch (java.io.IOException invalid) {
                throw fail(422, "EVALUATION_INVALID_ANSWER");
            }
            if (contract.valid(data)) {
                checkContent(data);
                return (ObjectNode) data;
            }
        }
        throw fail(422, "EVALUATION_INVALID_ANSWER");
    }

    @Override
    public ObjectNode generate(Accounts.Actor actor, String key, JsonNode request) throws Exception {
        checkContent(request);
        var context = (ObjectNode) request.deepCopy();
        context.remove(List.of("deployment_id", "confirmed_seeds"));
        var agent = role(actor, request.path("deployment_id").asText(), true);
        var result = agent.run(context.toString(), hash("seed/" + key));
        var answer = parse(result.text(), GENERATED);
        var inputs = new HashSet<String>();
        for (var seed : request.path("seeds")) inputs.add(seed.path("input").asText().strip());
        if (answer.path("items").size() != request.path("count").asInt())
            throw fail(422, "EVALUATION_INVALID_ANSWER");
        for (var item : answer.path("items"))
            if (!inputs.add(item.path("input").asText().strip())) throw fail(422, "EVALUATION_INVALID_ANSWER");
        return answer.put("run_id", result.runId());
    }

    // Cached compiled definitions can outlive a deleted deployment. Verify the actual
    // version references before dispatch, without resolving credentials or rebinding.
    private void checkTargetModels(Accounts.Actor actor, JsonNode definition) throws Exception {
        var pins = new HashSet<JsonNode>();
        for (var member : definition.path("members")) pins.add(member.path("model"));
        var roles = definition.at("/execution/modelRoles");
        pins.add(roles.path("decisionPin"));
        pins.add(roles.path("orchestrationPin"));
        tests.resources.db.read(c -> {
            for (var pin : pins) {
                if (!pin.path("id").asText().matches("[a-fA-F0-9-]{36}")) continue;
                if (one(c, """
                        SELECT r.id FROM studio_res_item_view r
                        JOIN studio_res_version_view v ON v.resource_id=r.id AND v.revision=?
                        WHERE r.id=? AND r.kind='deployment' AND r.deleted=FALSE
                          AND r.tenant_id=? AND r.space_id=? AND r.owner_id=?
                        """, pin.path("revision").asLong(), pin.get("id").asText(),
                        actor.tenantId(), actor.spaceId(), actor.userId()) == null)
                    throw fail(422, "EVALUATION_TARGET_MODEL_UNAVAILABLE");
            }
            return null;
        });
    }

    @Override
    public Experiment prepare(Accounts.Actor actor, JsonNode suite, JsonNode job) throws Exception {
        var plan = suite.path("evaluation_plan");
        checkContent(plan);
        checkContent(suite.path("cases"));
        var pinned = new HashMap<String, JsonNode>();
        String application = RequestFields.uuid(suite.path("application_id").asText());
        for (String field : List.of("candidate_version_id", "baseline_version_id")) {
            if (!job.has(field)) continue;
            String id = job.get(field).asText();
            var version = tests.fixedConfiguration(actor, application, id);
            if (!id.equals(AgentApplicationsApi.versionId(version))) throw fail(409, "CONFIGURATION_VERSION_MISMATCH");
            checkTargetModels(actor, version.path("definition"));
            tests.execution.validate(actor.principal(), version);
            pinned.put(id, version);
        }
        var judge = role(actor, job.path("judge_deployment_id").asText(), false);
        return (version, sample, key) -> {
            current(actor);
            var transcript = run(actor, pinned.get(version), sample.get("input").asText(), key);
            checkContent(transcript);
            current(actor);
            var context = JSON.createObjectNode();
            for (String field : List.of("scenario", "criteria", "threshold")) context.set(field, plan.get(field));
            for (String field : List.of("input", "expected_text", "rubrics", "expected_trajectory",
                    "must_call", "must_not_call", "expected_outcome")) {
                if (sample.has(field)) context.set(field, sample.get(field));
            }
            context.set("output_text", transcript.get("output_text"));
            context.set("tool_calls", transcript.get("tool_calls"));
            String input = context.toString();
            if (input.length() > 96_000) throw fail(422, "EVALUATION_INPUT_LIMIT");
            var result = judge.run(input, hash("judge/" + key));
            var answer = verdict(result, plan.get("threshold").asDouble());
            var observation = JSON.createObjectNode();
            observation.set("transcript", transcript);
            observation.set("judge", answer);
            return observation;
        };
    }

    private void current(Accounts.Actor actor) throws Exception {
        tests.resources.db.tx(c -> tests.resources.writeContext(c, actor));
    }

    static ObjectNode verdict(BuilderRuntime.Result result, double threshold) {
        var answer = parse(result.text(), VERDICT);
        boolean meaningful = answer.get("meaningful").asBoolean();
        boolean review = !meaningful || answer.get("needs_review").asBoolean();
        String label = !meaningful ? "not_meaningful" : review ? "review_required"
                : answer.get("score").asDouble() >= threshold ? "good_case" : "bad_case";
        return answer.put("needs_review", review).put("label", label)
                .put("threshold", threshold).put("run_id", result.runId());
    }

    private ObjectNode run(Accounts.Actor actor, JsonNode version, String input, String key) throws Exception {
        var principal = actor.memberPrincipal();
        var link = tests.execution.createSession(principal, version.get("id").asText(),
                version.get("revision").asLong(), key);
        String session = link.path("id").asText();
        long start = System.nanoTime();
        var receipt = tests.execution.send(principal, session, key, input);
        long timeout = TimeUnit.MILLISECONDS.toNanos(evaluation.targetTimeoutMs());
        while (System.nanoTime() - start < timeout) {
            var raw = tests.execution.runtimeEvents(principal, session, "0");
            var runs = LegacyExecutionProjection.runs(link, version, raw);
            if (runs.isEmpty()) checkManagedStartupFailure(link, receipt, key, input, raw);
            var run = AgentApplicationsApi.acknowledgedRun(runs, receipt, key, session,
                    AgentApplicationsApi.versionId(version));
            if (run != null && !"running".equals(run.path("status").asText())) {
                if ("unknown".equals(run.path("status").asText())) break;
                return transcript(run, raw, (System.nanoTime() - start) / 1_000_000);
            }
            if (!receipt.hasNonNull("inputEventSeq") || runs.size() > 1) break;
            long remaining = timeout - (System.nanoTime() - start);
            TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(evaluation.pollIntervalMs())));
        }
        throw fail(409, "EVALUATION_RESULT_UNKNOWN");
    }

    // Managed 2.0.5 can fail building the model after admission but before run_started.
    // Only the complete first turn of this evaluation's private chat proves that failure.
    private static final List<String> STARTUP_EVENTS = List.of(
            "user.message", "session.status_running", "session.error", "session.status_terminated");
    private static final Set<String> MANAGED_EVENT_FIELDS = Set.of(
            "id", "sessionId", "seq", "type", "payload", "processedAt", "createdAt");

    private static boolean sameIdentifier(JsonNode expected, JsonNode actual) {
        return expected.isTextual() && !expected.textValue().isBlank() && expected.equals(actual);
    }

    static void checkManagedStartupFailure(JsonNode link, JsonNode receipt, String key, String input, JsonNode raw) {
        if (!raw.isArray() || raw.size() != STARTUP_EVENTS.size()
                || !"managed".equals(link.path("runner").textValue())
                || !"running".equals(receipt.path("status").textValue())
                || receipt.has("runId") || receipt.has("run_id")
                || !key.equals(receipt.at("/studio/requestKey").textValue())
                || !"0".equals(receipt.at("/studio/beforeSequence").textValue())
                || !"1".equals(receipt.path("inputEventSeq").textValue())
                || !sameIdentifier(receipt.path("inputEventId"), raw.get(0).path("id"))
                || !sameIdentifier(link.path("officialChatId"), receipt.path("chatId"))
                || !sameIdentifier(link.path("officialSessionId"), receipt.path("sessionId"))
                || !sameIdentifier(link.path("officialRuntimeSessionId"), receipt.path("runtimeSessionId"))) return;
        String session = link.get("officialRuntimeSessionId").textValue();
        var ids = new HashSet<String>();
        for (int i = 0; i < raw.size(); i++) {
            var event = raw.get(i);
            String id = event.path("id").textValue();
            if (id == null || id.isBlank() || !ids.add(id)
                    || !session.equals(event.path("sessionId").textValue())
                    || !Integer.toString(i + 1).equals(event.path("seq").asText())
                    || !STARTUP_EVENTS.get(i).equals(event.path("type").textValue())
                    || event.path("payload").size() != (i == 3 ? 2 : 1)) return;
            // A child source or any run/turn association makes attribution ambiguous.
            for (var fields = event.fieldNames(); fields.hasNext(); )
                if (!MANAGED_EVENT_FIELDS.contains(fields.next())) return;
        }
        var error = raw.at("/2/payload/error");
        if (input.strip().equals(raw.at("/0/payload/text").textValue())
                && "running".equals(raw.at("/1/payload/status").textValue())
                && "turn_failed".equals(error.path("code").textValue())
                && session.equals(error.path("session_id").textValue())
                && "not_retrying".equals(error.path("retry_status").textValue())
                && "terminated".equals(raw.at("/3/payload/status").textValue())
                && error.equals(raw.at("/3/payload/stopReason/error")))
            throw fail(422, "EVALUATION_TARGET_FAILED");
    }

    static ObjectNode transcript(JsonNode run, JsonNode events, long elapsed) {
        String output = run.at("/result/text").asText("");
        if (!"succeeded".equals(run.path("status").asText()) || output.isBlank() || output.length() > 32768)
            throw fail(422, "EVALUATION_TARGET_FAILED");
        String runId = run.path("id").asText();
        var transcript = JSON.createObjectNode().put("status", "completed").put("run_id", runId)
                .put("session_id", run.path("sessionId").asText()).put("output_text", output)
                .put("latency_ms", run.path("durationMs").asLong(elapsed));
        transcript.putObject("outcome");
        var calls = transcript.putArray("tool_calls");
        for (var event : LegacyExecutionProjection.forRun(events, runId)) {
            if (!Set.of("agent.tool_use", "tool.call").contains(LegacyExecutionProjection.type(event))) continue;
            String name = event.at("/payload/name").asText("");
            if (name.isBlank() || calls.size() >= 128) throw fail(422, "EVALUATION_TARGET_FAILED");
            // Raw tool arguments may contain secrets. A missing argument cannot satisfy a subset assertion.
            calls.addObject().put("name", name).put("status", "observed").putObject("arguments");
        }
        return transcript;
    }
}
