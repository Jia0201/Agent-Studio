package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.BuilderConversations;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.ExecutionResources.BuilderModel;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * One gateway chat per business conversation. Legacy commands without a conversation ID
 * remain single-use. The owning editor still controls drafts, approvals and command receipts.
 */
public final class BuilderRuntime {
    public record Result(String text, String sessionId, String runId) {}

    private static final long BUILDER_TIMEOUT = Duration.ofSeconds(90).toNanos();
    private static final int BUILDER_MODEL_TIMEOUT_MS = 80_000;
    private final ExecutionResources resources;
    private final ExecutionLinks links;
    private final OfficialServiceClient official;

    private final BuilderConversations conversations;

    BuilderRuntime(Resources resources, ExecutionLinks links, OfficialServiceClient official, Jdbc db) {
        this.conversations = new BuilderConversations(db);
        this.resources = new ExecutionResources(resources);
        this.links = links;
        this.official = official;
    }

    /** Home requests require the scoped gateway before owner lookup or registration. Never retry a submitted turn. */
    public Result generateAgent(
            Accounts.Actor actor,
            String deploymentId,
            String systemPrompt,
            String context,
            String key,
            Consumer<String> delta,
            BuilderRunRecords records)
            throws Exception {
        if (!links.scopedGatewayConfigured() || !links.pushesTurns()) throw fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
        var selected = records.binding() == null ? builderModel(actor, deploymentId) : null;
        return generate(BuiltinAgent.AGENT, actor, deploymentId, systemPrompt, context, key, delta, records,
                null, BUILDER_TIMEOUT, selected);
    }

    public BuilderModel builderModel(Accounts.Actor actor, String deploymentId) throws Exception {
        if (!links.scopedGatewayConfigured() || !links.pushesTurns())
            throw fail(503, "AGENT_GATEWAY_UNAVAILABLE");
        return resources.builderModel(actor, RequestFields.uuid(deploymentId));
    }

    /** Runs only the registration portion of a turn. No chat, files from a user, or inference. */
    public void preload(Accounts.Actor actor, BuiltinAgent identity, BuilderModel model,
            String prompt) throws Exception {
        if (!identity.inlineFiles() || model == null || !links.scopedGatewayConfigured() || !links.pushesTurns())
            throw fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
        var owner = actor.memberPrincipal();
        verifyScope(owner);
        var id = model.reference(owner).path("id").asText();
        links.registerBuilder(owner, definition(identity, owner, id, prompt, BUILDER_MODEL_TIMEOUT_MS, model), model);
    }

    private void verifyScope(WorkspacePrincipal owner) throws Exception {
        var scope = official.scope(owner);
        if (!scope.path("dynamic").asBoolean()
                && !owner.userId().equals(scope.path("userId").asText()))
            throw fail(503, "BUILDER_RUNTIME_REQUIRES_ISOLATED_SCOPE");
    }

    public Result generateSkill(
            Accounts.Actor actor,
            BuilderModel model,
            String systemPrompt,
            String context,
            String key,
            Consumer<String> delta,
            BuilderRunRecords records)
            throws Exception {
        // Registration, dispatch and live events must share the same owner-scoped gateway.
        if (!links.scopedGatewayConfigured() || !links.pushesTurns())
            throw fail(503, "AGENT_GATEWAY_UNAVAILABLE");
        if (model == null) throw fail(409, "BUILDER_MODEL_UNAVAILABLE");
        var reference = model.reference(actor.principal());
        return generate(BuiltinAgent.SKILL, actor, reference.path("id").asText(), systemPrompt,
                context, key, delta, records, null, BUILDER_TIMEOUT, model);
    }

    /** A card proposal can read pinned design skills, never session files or business tools. */
    public Result generateCard(
            Accounts.Actor actor, String deploymentId, String systemPrompt, String context, String key)
            throws Exception {
        return generateCard(actor, deploymentId, systemPrompt, context, key, BuilderRunRecords.forCard(null));
    }

    public Result generateCard(Accounts.Actor actor, String deploymentId, String systemPrompt, String context,
            String key, BuilderRunRecords records) throws Exception {
        if (!links.scopedGatewayConfigured() || !links.pushesTurns())
            throw fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
        return generate(BuiltinAgent.CARD, actor, deploymentId, systemPrompt, context, key, null,
                records, null, BUILDER_TIMEOUT, null);
    }

    /** Pin the entire definition, including its model revision, for the lifetime of the job. */
    public interface EvaluationTurn {
        default Result run(String context, String key) throws Exception {
            return run(context, key, null);
        }
        Result run(String context, String key, String conversationId) throws Exception;
    }

    public EvaluationTurn evaluation(Accounts.Actor actor, String deployment, EvaluationConfiguration settings, boolean seed)
            throws Exception {
        if (!links.scopedGatewayConfigured() || !links.pushesTurns())
            throw fail(503, "EVALUATION_RUNTIME_UNAVAILABLE");
        BuiltinAgent identity = seed ? BuiltinAgent.SEED : BuiltinAgent.JUDGE;
        String prompt = seed ? settings.seedPrompt() : settings.judgePrompt();
        var fixed = definition(identity, actor.memberPrincipal(), RequestFields.uuid(deployment), prompt,
                settings.modelTimeoutMs(), null);
        long timeout = Duration.ofMillis(settings.roleTimeoutMs()).toNanos();
        return (context, key, conversation) -> generate(identity, actor, deployment, prompt, context, key, null,
                new BuilderRunRecords(null).conversation(conversation), fixed, timeout, null);
    }

    private Result generate(BuiltinAgent identity, Accounts.Actor actor, String deploymentId,
            String systemPrompt, String context, String key, Consumer<String> delta, BuilderRunRecords records,
            JsonNode fixed, long timeout, BuilderModel preparedModel) throws Exception {
        RequestFields.requestKey(key);
        long deadline = System.nanoTime() + timeout;
        var owner = actor.principal();
        verifyScope(owner);
        if (records.conversationId() == null)
            return dispatch(identity, actor, deploymentId, systemPrompt, context, key, delta, records,
                    fixed, deadline, preparedModel);

        try (var opening = conversations.acquire(owner, identity.runtimeId(), records.conversationId(),
                RequestFields.uuid(deploymentId), Duration.ofNanos(timeout))) {
            records.resume(opening.binding());
            var result = dispatch(identity, actor, deploymentId, systemPrompt, context, key, delta, records,
                    fixed, deadline, preparedModel);
            try {
                opening.complete(records.binding());
            } catch (Exception failed) {
                // A lost COMMIT acknowledgement may mean the binding is already durable.
                // Only a successful withdrawal of our own reservation proves otherwise.
                try {
                    if (opening.release()) records.discardUncommitted();
                } catch (Exception cleanup) {
                    failed.addSuppressed(cleanup);
                    org.slf4j.LoggerFactory.getLogger(BuilderRuntime.class)
                            .warn("builder_cleanup_unconfirmed operation=release");
                }
                var unknown = fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
                unknown.initCause(failed);
                throw unknown;
            }
            return result;
        }
    }

    private Result dispatch(BuiltinAgent identity, Accounts.Actor actor, String deploymentId, String systemPrompt,
            String context, String key, Consumer<String> delta, BuilderRunRecords records,
            JsonNode fixed, long deadline, BuilderModel preparedModel) throws Exception {
        var owner = actor.principal();
        if (identity == BuiltinAgent.CARD && records.binding() == null)
            preparedModel = builderModel(actor, deploymentId);
        var saved = records.binding() != null ? JSON.createObjectNode().put("id", identity.runtimeId()).put("revision", 1)
                : fixed != null ? fixed
                : definition(identity, owner, RequestFields.uuid(deploymentId), systemPrompt,
                        BUILDER_MODEL_TIMEOUT_MS, preparedModel);
        boolean resume = records.binding() != null;
        JsonNode chat = resume ? records.binding() : open(owner, identity, saved, preparedModel, key, deadline);
        ApplicationRuntime.AGENTSCOPE.verifyChat(chat);
        String sessionId = identifier(chat, "runtimeSessionId");
        var sandbox = new BuilderSandboxSession(official, owner, chat);
        // A new admission must be empty. Only a server-bound conversation may already contain turns.
        if (identity.readsSkills()) records.allowBuiltinSkillRead();
        var skillPreview = identity == BuiltinAgent.SKILL ? records.skillPreview() : null;
        if (!resume && !freshChat(owner, sessionId)) throw fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
        boolean replied = false;
        boolean dispatching = false;
        try {
            records.scopedRuntime(official.isolated());
            checkDeadline(deadline);
            var turn = JSON.createObjectNode().put("message", context);
            if (identity == BuiltinAgent.AGENT) records.attachDraft(turn, identifier(chat, "agentId"));
            records.prepareFiles(links, owner, sessionId, turn);
            checkDeadline(deadline);
            dispatching = true;
            var receipt = links.send(owner, sandbox, turn);
            try (var live = links.followTurn(owner, sandbox, receipt);
                    var draft = records.draftProgress()) {
                records.submitted();
                var feed = delta == null && skillPreview == null ? null : new BuilderReplyFeed(
                        sessionId, records.fileAccess() || identity.readsSkills(),
                        identity == BuiltinAgent.SKILL ? 4000 : 2000, draft != null ? draft : skillPreview);
                var result = consume(live, sandbox, receipt.runId(), sessionId, saved, context, deadline, owner, identity, chat,
                        records, feed, delta);
                records.reply();
                replied = true;
                return result;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        } catch (ConfigurationStore.Failure failure) {
            if (!dispatching || failure.getMessage().startsWith("BUILDER_")) throw failure;
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        } catch (Exception unknown) {
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        } finally {
            if (replied && records.retainsSession()) {
                records.retained(chat, resume ? null : sandbox::close);
            } else if (resume) {
                sandbox.cancelUnfinished();
            } else {
                sandbox.close();
                if (replied) records.sandboxClosed();
            }
        }
    }

    private JsonNode open(WorkspacePrincipal owner, BuiltinAgent identity, JsonNode saved, BuilderModel preparedModel,
            String key, long deadline) throws Exception {
        JsonNode prepared;
        try {
            prepared = links.registerBuilder(owner, saved, preparedModel);
        } catch (Exception error) {
            throw admissionFailure(error);
        }
        var input =
                JSON.createObjectNode()
                        .put("tenant", prepared.path("officialTenant").asText())
                        .put("namespace", prepared.path("officialNamespace").asText())
                        .put("agentId", prepared.path("officialAgentId").asText())
                        .put("title", identity.displayName() + " " + hash(key).substring(0, 16));
        checkDeadline(deadline);
        JsonNode chat;
        try {
            chat = official.request(owner, "POST", "/api/v1/chats", input).path("chat");
        } catch (Exception error) {
            throw admissionFailure(error);
        }
        for (String field : List.of("tenant", "namespace", "agentId"))
            if (!input.path(field).equals(chat.path(field)))
                throw fail(502, "OFFICIAL_SCOPE_MISMATCH");
        return chat;
    }

    private Result consume(TurnStream live, BuilderSandboxSession sandbox, String runId, String sessionId,
            JsonNode saved, String context, long deadline, WorkspacePrincipal owner, BuiltinAgent identity, JsonNode chat,
            BuilderRunRecords records, BuilderReplyFeed feed,
            Consumer<String> delta) throws Exception {
        var events = JSON.createArrayNode();
        boolean verified = false;
        while (true) {
            checkDeadline(deadline);
            var item = live.next(deadline);
            if (item == null) throw fail(504, "BUILDER_RESULT_TIMEOUT");
            String type = LegacyExecutionProjection.type(item);
            sandbox.verifyEvent(item);
            if (verified && feed != null) {
                feed.pushed(item, live.replyDelta(runId, item));
                feed.drain(delta);
            }
            if ("agent.output.delta".equals(type)) {
                live.retainDelta(JSON.createObjectNode().put("type", type).set("seq", item.get("seq")));
                continue;
            }
            if (events.size() >= 10000) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            events.add(item);
            if (!type.startsWith("session.") && !type.startsWith("agent.tool")
                    && !type.equals("span.model_request_start") && !type.equals("span.model_request_end")
                    && !type.equals("tool.call") && !type.equals("tool.result")
                    && !type.equals("agent.message") && !type.equals("skill.loaded")) continue;
            var run = currentRun(sessionId, saved, events, context);
            if (run == null) continue;
            sandbox.verify(events, run, context);
            verified = context.strip().equals(run.path("input").asText());
            records.observe(sessionId, identifier(run, "id"), events);
            var completed = result(sessionId, run);
            if (completed != null) {
                var window = live.observationWindow(events);
                if (identity == BuiltinAgent.AGENT) {
                    records.capture((session, reply) ->
                            BuilderObservation.publish(links, owner, identity, session, chat, window, reply));
                } else {
                    BuilderObservation.publish(links, owner, identity,
                            records.conversationId() != null ? sessionId
                                    : official.isolated() ? completed.runId() : sessionId, chat, window, null);
                }
                return completed;
            }
        }
    }

    private Exception admissionFailure(Exception failure) {
        // A gateway failure before dispatch can also mean the session store is offline.
        if (failure instanceof java.io.IOException) return fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
        if (failure instanceof ConfigurationStore.Failure f) {
            String code = f.getMessage();
            if (code.startsWith("SANDBOX_")) return BuilderSandboxSession.unavailable(official);
            if ("AGENT_RUNTIME_UNAVAILABLE".equals(code) || code.startsWith("OFFICIAL_SERVICE_HTTP_5")
                    || code.startsWith("OFFICIAL_RUNTIME_HTTP_5"))
                return fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
        }
        return failure;
    }

    private boolean freshChat(WorkspacePrincipal owner, String sessionId) throws Exception {
        JsonNode events;
        try {
            events = official.runtimeHistory(owner, sessionId, "0");
        } catch (ConfigurationStore.Failure failure) {
            // A freshly created control-plane chat may not yet be readable on the data plane.
            if ("OFFICIAL_RUNTIME_HTTP_404".equals(failure.getMessage())) return false;
            throw admissionFailure(failure);
        } catch (java.io.IOException unavailable) {
            return false;
        }
        if (events == null || !events.isArray()) return false;
        boolean fresh = true;
        for (var event : events) {
            if (event.has("sessionId") && !sessionId.equals(event.path("sessionId").textValue()))
                throw fail(502, "OFFICIAL_SCOPE_MISMATCH");
            String type = LegacyExecutionProjection.type(event);
            if ("user.message".equals(type) || "session.run_started".equals(type)
                    || type.startsWith("agent.")) throw fail(502, "OFFICIAL_SCOPE_MISMATCH");
            if (!"session.status_created".equals(type)) fresh = false;
        }
        return fresh;
    }

    private JsonNode definition(BuiltinAgent identity, WorkspacePrincipal owner, String deploymentId,
            String systemPrompt, int modelTimeoutMs, BuilderModel preparedModel)
            throws Exception {
        var definition =
                JSON.createObjectNode()
                        .put("schemaVersion", "agent-definition/1")
                        .put("name", identity.displayName())
                        .put("entryMemberKey", "main");
        var limits = definition.putObject("limits").put("timeoutMs", modelTimeoutMs);
        // Interactive assistants share the runtime ceiling. Evaluation roles have no tools.
        limits.put("maxIterations", identity.readsSkills() ? 32 : 1);
        var member =
                definition
                        .putArray("members")
                        .addObject()
                        .put("key", "main")
                        .put("name", identity.displayName())
                        .put("systemPrompt", systemPrompt.strip());
        if (preparedModel != null) {
            member.set("model", preparedModel.reference(owner));
        } else {
            var deployment = resources.currentResource(owner, "deployment", deploymentId);
            member.putObject("model").put("id", deploymentId).put("revision", deployment.path("revision").asText());
        }
        member.putObject("parameters");
        member.putArray("skills");
        member.putArray("mcpBindings");
        member.putArray("allowTargets");
        // All three creation assistants have one model and no user mounts.
        var frozen = preparedModel == null ? resources.freezeDefinition(owner, definition) : definition;
        // A new registry version, reference or tool pin must invalidate both compilation and registration.
        var snapshot = JSON.writeValueAsString(List.of(frozen, identity.version(), identity.pins(), identity.files()));
        return JSON.createObjectNode()
                .put("id", identity.runtimeId())
                .put("revision", 1)
                .put("contentSha256", hash(snapshot))
                .set("definition", frozen);
    }

    static Result project(String sessionId, JsonNode saved, JsonNode events, String context) {
        return result(sessionId, currentRun(sessionId, saved, events, context));
    }

    private static JsonNode currentRun(String sessionId, JsonNode saved, JsonNode events, String context) {
        if (!events.isArray()) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        var link = JSON.createObjectNode().put("id", sessionId);
        var runs = LegacyExecutionProjection.runs(link, saved, events);
        if (runs.isEmpty()) {
            for (var event : events)
                if ("session.error".equals(LegacyExecutionProjection.type(event)))
                    throw fail(502, "BUILDER_MODEL_FAILED");
            return null;
        }
        if (runs.size() != 1) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        var run = runs.get(0);
        if (!run.path("input").asText().isEmpty()
                && !context.strip().equals(run.path("input").asText()))
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        return run;
    }

    private static Result result(String sessionId, JsonNode run) {
        if (run == null) return null;
        return switch (run.path("status").asText()) {
            case "running" -> null;
            case "succeeded" -> {
                String text = run.at("/result/text").asText("");
                if (text.isBlank()) throw fail(502, "BUILDER_MODEL_EMPTY");
                yield new Result(text, sessionId, identifier(run, "id"));
            }
            case "failed", "cancelled", "waiting_tool_confirmation" ->
                    throw fail(502, "BUILDER_MODEL_FAILED");
            default -> throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        };
    }

    private static String identifier(JsonNode item, String field) {
        String value = item.path(field).asText("");
        if (!value.matches("[A-Za-z0-9_-]{1,128}")) throw fail(502, "OFFICIAL_SESSION_ID_MISSING");
        return value;
    }

    private static void checkDeadline(long deadline) {
        if (System.nanoTime() - deadline >= 0) throw fail(504, "BUILDER_RESULT_TIMEOUT");
    }
}
