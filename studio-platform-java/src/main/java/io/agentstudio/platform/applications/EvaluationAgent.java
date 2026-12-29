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
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.validation.RequestFields;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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

    @Override
    public java.util.concurrent.Executor caseExecutor() { return tests.evaluationCases; }

    @Override
    public int parallelism() { return tests.evaluationCases.getMaximumPoolSize(); }

    /** Both execution and full-session isolation use the Agent gateway. Native mode cannot run evaluations. */
    private void requireGateway() {
        EvaluationTarget.requireGateway(tests.execution, sandboxRequired);
    }

    private BuilderRuntime.EvaluationTurn role(Accounts.Actor actor, String model, boolean seed) throws Exception {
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

    /** Project only the materials for this invocation. Approval and routing stay on the platform. */
    static ObjectNode generationContext(JsonNode request) {
        var context = JSON.createObjectNode();
        for (String field : List.of("stage", "scenario", "criteria", "count", "materials")) {
            context.set(field, request.get(field));
        }
        if ("expand".equals(request.path("stage").asText()) && request.path("confirmed_seeds").asBoolean()) {
            context.set("seeds", request.get("seeds"));
        }
        return context;
    }

    /** The current evidence excludes routing data, pass thresholds and other samples. */
    static ObjectNode judgeContext(JsonNode plan, JsonNode sample, JsonNode transcript) {
        var context = JSON.createObjectNode();
        context.set("scenario", plan.get("scenario"));
        context.set("criteria", plan.get("criteria"));
        for (String field : List.of("input", "expected_text", "rubrics", "expected_trajectory",
                "trajectory_match_mode", "must_call", "must_not_call", "expected_outcome")) {
            if (sample.has(field)) context.set(field, sample.get(field));
        }
        if (transcript.has("context_turns")) context.set("context_turns", transcript.get("context_turns"));
        context.set("output_text", transcript.get("output_text"));
        context.set("tool_calls", transcript.get("tool_calls"));
        return context;
    }

    static String generationConversation(Accounts.Actor actor, JsonNode request) {
        if (!request.has("conversation_id")) return null;
        String editor = RequestFields.uuid(request.get("conversation_id").asText());
        return RequestFields.versionId(actor, "evaluation/seed/" + editor, request.path("deployment_id"));
    }

    @Override
    public ObjectNode generate(Accounts.Actor actor, String key, JsonNode request) throws Exception {
        requireGateway();
        checkContent(request);
        var context = generationContext(request);
        var agent = role(actor, request.path("deployment_id").asText(), true);
        var result = agent.run(context.toString(), hash("seed/" + key), generationConversation(actor, request));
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

    private Map<String, ConfigurationStore.Revision> releases(
            Accounts.Actor actor, String application, JsonNode job) throws Exception {
        var pinned = new HashMap<String, ConfigurationStore.Revision>();
        for (String field : List.of("candidate_version_id", "baseline_version_id")) {
            if (!job.has(field)) continue;
            String id = job.get(field).asText();
            var revision = tests.fixedConfiguration(actor, application, id);
            var version = revision.saved();
            if (!id.equals(AgentApplicationsApi.versionId(version))) throw fail(409, "CONFIGURATION_VERSION_MISMATCH");
            checkTargetModels(actor, version.path("definition"));
            tests.execution.validate(actor.principal(), version);
            pinned.put(id, revision);
        }
        return Map.copyOf(pinned);
    }

    @Override
    public Experiment prepareSkill(Accounts.Actor actor, JsonNode suite, JsonNode job, String versionId)
            throws Exception {
        requireGateway();
        EvaluationSkillTrial.validate(suite);
        var pinned = releases(actor, RequestFields.uuid(job.path("application_id").asText()), job);
        String candidate = job.path("candidate_version_id").asText();
        String baseline = job.path("baseline_version_id").textValue();
        var evidence = EvaluationSkillEvidence.bind(suite.path("skill"), versionId,
                pinned.get(candidate).saved().path("definition"),
                baseline == null ? null : pinned.get(baseline).saved().path("definition"));
        var judge = suite.path("benchmark_cases").isEmpty() ? null
                : role(actor, job.path("judge_deployment_id").asText(), false);
        return new EvaluationSkillTrial(candidate, baseline, evidence, job.path("threshold").asDouble(),
                (version, input, key) -> {
                    current(actor);
                    return EvaluationTarget.execute(tests.execution, actor, pinned.get(version), input, key,
                            evaluation, (runId, before) -> {});
                },
                judge == null ? null : (context, key, conversation) -> {
                    current(actor);
                    return judge.run(context, key, conversation);
                });
    }

    @Override
    public Experiment prepare(Accounts.Actor actor, JsonNode suite, JsonNode job) throws Exception {
        requireGateway();
        var plan = suite.path("evaluation_plan");
        checkContent(plan);
        checkContent(suite.path("cases"));
        var pinned = releases(actor, RequestFields.uuid(suite.path("application_id").asText()), job);
        var judge = role(actor, job.path("judge_deployment_id").asText(), false);
        return (version, sample, key, judgeConversationId) -> {
            var turns = JSON.createArrayNode();
            int size = 0;
            if ("continue".equals(job.path("context_mode").asText())) {
                for (var query : sample.path("context_queries")) {
                    current(actor);
                    String turnKey = hash("context/" + key + "/" + turns.size());
                    var prior = EvaluationTarget.execute(tests.execution, actor, pinned.get(version),
                            query.textValue(), key, turnKey, evaluation, (runId, before) -> {});
                    var reply = transcript(prior.run(), prior.events(), prior.elapsedMillis());
                    checkContent(reply);
                    size += query.textValue().length() + reply.get("output_text").asText().length();
                    if (size > 64000) throw fail(422, "EVALUATION_INPUT_LIMIT");
                    turns.addObject().put("input", query.textValue()).put("run_id", reply.get("run_id").asText())
                            .put("output_text", reply.get("output_text").asText());
                }
            }
            current(actor);
            var target = EvaluationTarget.execute(tests.execution, actor, pinned.get(version),
                    sample.get("input").asText(), key, evaluation, (runId, before) -> {});
            var transcript = transcript(target.run(), target.events(), target.elapsedMillis());
            if (!turns.isEmpty()) transcript.set("context_turns", turns);
            checkContent(transcript);
            current(actor);
            String input = judgeContext(plan, sample, transcript).toString();
            if (input.length() > 96_000) throw fail(422, "EVALUATION_INPUT_LIMIT");
            var result = judge.run(input, hash("judge/" + key), judgeConversationId);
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
            if (!EvaluationTarget.isToolCall(event)) continue;
            String name = EvaluationTarget.toolName(event);
            if (name == null || calls.size() >= 128) throw fail(422, "EVALUATION_TARGET_FAILED");
            // Raw tool arguments may contain secrets. A missing argument cannot satisfy a subset assertion.
            calls.addObject().put("name", name).put("status", "observed").putObject("arguments");
        }
        return transcript;
    }
}
