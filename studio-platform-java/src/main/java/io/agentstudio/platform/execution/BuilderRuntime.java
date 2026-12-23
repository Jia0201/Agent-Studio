package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * One private AgentScope chat per command with optional, turn-scoped file tools. Only the builder store owns the conversation,
 * approvals and idempotency claims. No application, playground session or debug link is created.
 */
public final class BuilderRuntime {
    public record Result(String text, String sessionId, String runId) {}

    // Only server code selects a built-in. Each definition has its own version and registration key.
    private enum Identity {
        SEED("studio-internal-eval-seed-v1", "种子问题生成助手"),
        JUDGE("studio-internal-eval-judge-v1", "评测助手"),
        AGENT("studio-internal-builder-v2", "Agent 创建助手"),
        SKILL("studio-internal-skill-builder-v1", "Skill 创建助手"),
        CARD("studio-internal-a2ui-builder-v1", "卡片设计助手");

        final String id;
        final String name;

        Identity(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    static boolean knownDefinition(JsonNode saved) {
        for (var identity : Identity.values()) {
            if (identity.id.equals(saved.path("id").textValue())
                    && identity.name.equals(saved.at("/definition/name").textValue())
                    && identity.name.equals(saved.at("/definition/members/0/name").textValue()))
                return true;
        }
        return false;
    }

    static final String NO_MEMORY_FILE = ".studio-builder-no-memory-v1";
    private static final long BUILDER_TIMEOUT = Duration.ofSeconds(90).toNanos();
    private static final int BUILDER_MODEL_TIMEOUT_MS = 80_000;
    private final ExecutionResources resources;
    private final ExecutionLinks links;
    private final OfficialServiceClient official;

    BuilderRuntime(Resources resources, ExecutionLinks links, OfficialServiceClient official) {
        this.resources = new ExecutionResources(resources);
        this.links = links;
        this.official = official;
    }

    /** The caller must durably claim key before entering. Never retry a submitted turn. */
    public Result generate(
            Accounts.Actor actor,
            String deploymentId,
            String systemPrompt,
            String context,
            String key)
            throws Exception {
        return generate(actor, deploymentId, systemPrompt, context, key, null);
    }

    public Result generate(
            Accounts.Actor actor,
            String deploymentId,
            String systemPrompt,
            String context,
            String key,
            Consumer<String> delta)
            throws Exception {
        return generate(actor, deploymentId, systemPrompt, context, key, delta, new BuilderRunRecords(null));
    }

    public Result generate(
            Accounts.Actor actor,
            String deploymentId,
            String systemPrompt,
            String context,
            String key,
            Consumer<String> delta,
            BuilderRunRecords records)
            throws Exception {
        return generate(Identity.AGENT, actor, deploymentId, systemPrompt, context, key, delta, records);
    }

    public Result generateSkill(
            Accounts.Actor actor,
            String deploymentId,
            String systemPrompt,
            String context,
            String key,
            Consumer<String> delta,
            BuilderRunRecords records)
            throws Exception {
        return generate(Identity.SKILL, actor, deploymentId, systemPrompt, context, key, delta, records);
    }

    /** A card proposal has no tools, files, delegated members or shared conversation state. */
    public Result generateCard(
            Accounts.Actor actor, String deploymentId, String systemPrompt, String context, String key)
            throws Exception {
        return generate(Identity.CARD, actor, deploymentId, systemPrompt, context, key, null,
                new BuilderRunRecords(null));
    }

    /** Pin the entire definition, including its model revision, for the lifetime of the job. */
    public interface EvaluationTurn {
        Result run(String context, String key) throws Exception;
    }

    public EvaluationTurn evaluation(Accounts.Actor actor, String deployment, EvaluationConfiguration settings, boolean seed)
            throws Exception {
        Identity identity = seed ? Identity.SEED : Identity.JUDGE;
        String prompt = seed ? settings.seedPrompt() : settings.judgePrompt();
        var fixed = definition(identity, actor.memberPrincipal(), RequestFields.uuid(deployment), prompt, false,
                settings.modelTimeoutMs());
        long timeout = Duration.ofMillis(settings.roleTimeoutMs()).toNanos();
        return (context, key) -> generate(identity, actor, deployment, prompt, context, key, null,
                new BuilderRunRecords(null), fixed, timeout);
    }

    private Result generate(
            Identity identity,
            Accounts.Actor actor,
            String deploymentId,
            String systemPrompt,
            String context,
            String key,
            Consumer<String> delta,
            BuilderRunRecords records)
            throws Exception {
        return generate(identity, actor, deploymentId, systemPrompt, context, key, delta, records, null, BUILDER_TIMEOUT);
    }

    private Result generate(Identity identity, Accounts.Actor actor, String deploymentId,
            String systemPrompt, String context, String key, Consumer<String> delta, BuilderRunRecords records,
            JsonNode fixed, long timeout) throws Exception {
        RequestFields.requestKey(key);
        long deadline = System.nanoTime() + timeout;
        var owner = actor.principal();
        var scope = official.scope(owner);
        if (!scope.path("dynamic").asBoolean()
                && !owner.userId().equals(scope.path("userId").asText()))
            throw fail(503, "BUILDER_RUNTIME_REQUIRES_ISOLATED_SCOPE");
        var saved = fixed != null ? fixed
                : definition(identity, owner, RequestFields.uuid(deploymentId), systemPrompt, records.fileAccess(),
                        BUILDER_MODEL_TIMEOUT_MS);
        JsonNode prepared;
        try {
            prepared = links.registerBuilder(owner, saved);
        } catch (Exception error) {
            throw admissionFailure(error);
        }
        var input =
                JSON.createObjectNode()
                        .put("tenant", prepared.path("officialTenant").asText())
                        .put("namespace", prepared.path("officialNamespace").asText())
                        .put("agentId", prepared.path("officialAgentId").asText())
                        .put("title", identity.name + " " + hash(key).substring(0, 16));
        checkDeadline(deadline);
        JsonNode chat;
        try {
            chat = official.request(owner, "POST", "/api/v1/chats", input).path("chat");
        } catch (Exception error) {
            throw admissionFailure(error);
        }
        ApplicationRuntime.AGENTSCOPE.verifyChat(chat);
        for (String field : List.of("tenant", "namespace", "agentId"))
            if (!input.path(field).equals(chat.path(field)))
                throw fail(502, "OFFICIAL_SCOPE_MISMATCH");
        String chatId = identifier(chat, "id");
        String sessionId = identifier(chat, "runtimeSessionId");
        String controlSessionId = identifier(chat, "sessionId");
        var sandbox = official.scoped() ? new BuilderSandboxSession(official, owner, chat) : null;
        if (sandbox == null && !ApplicationRuntime.AGENTSCOPE.matchesChat(chat, official.mode()))
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        // Do not dispatch, interrupt or delete an existing chat, even for the same owner.
        var skillPreview = identity == Identity.SKILL ? records.skillPreview() : null;
        boolean requested = delta != null || skillPreview != null;
        boolean fresh = (requested || sandbox != null) && freshChat(owner, sessionId);
        if (sandbox != null && !fresh) throw fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
        boolean replied = false;
        boolean dispatching = false;
        try (var feed = new BuilderReplyFeed(sessionId, records.fileAccess(),
                identity == Identity.SKILL ? 4000 : 2000, skillPreview)) {
            if (sandbox != null) records.scopedRuntime(official.isolated());
            else records.runtime();
            checkDeadline(deadline);
            boolean preview = requested && fresh;
            // The in-process delta bus has no replay cursor. Subscribe to the empty private
            // chat before dispatch, but keep every byte private until receipt + run validation.
            if (preview) feed.subscribe(official, owner);
            checkDeadline(deadline);
            var turn = JSON.createObjectNode().put("message", context);
            records.prepareFiles(links, owner, sessionId, turn);
            dispatching = true;
            var receipt =
                    official.request(
                            owner,
                            "POST",
                            "/api/v1/chats/" + chatId + "/turns",
                            turn);
            if (records.fileAccess() && !turn.at("/fileContext/runId").equals(receipt.path("runId")))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            if (sandbox != null) sandbox.submitted(receipt, chatId);
            else if (receipt.has("isolation") || !chatId.equals(receipt.path("chatId").textValue())
                    || !sessionId.equals(receipt.path("runtimeSessionId").asText())
                    || !controlSessionId.equals(receipt.path("sessionId").asText()))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            records.submitted();
            // This private, newly created chat receives exactly one message. Once dispatched,
            // only read events from the runtime session acknowledged by the control plane.
            for (long delay = 100; ; delay = Math.min(1000, delay * 2)) {
                checkDeadline(deadline);
                var events = official.runtimeHistory(owner, sessionId, "0");
                checkDeadline(deadline);
                var run = currentRun(sessionId, saved, events, context);
                if (sandbox != null && run != null) sandbox.verify(events, run, context);
                if (run != null) records.observe(sessionId, identifier(run, "id"), events);
                // Do not expose previews until the persisted root has the expected input.
                boolean canPreview = preview && run != null && context.strip().equals(run.path("input").asText());
                var result = result(sessionId, run);
                if (result != null) {
                    // Fast turns can complete before the first status read returns.
                    if (canPreview) feed.drain(delta);
                    records.reply();
                    replied = true;
                    return result;
                }
                if (canPreview) feed.await(delay, delta);
                else Thread.sleep(delay);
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
            if (sandbox != null) {
                sandbox.close();
                if (replied) records.sandboxClosed();
            }
        }
    }

    private Exception admissionFailure(Exception failure) {
        if (!official.scoped()) return failure;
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

    private JsonNode definition(Identity identity, WorkspacePrincipal owner, String deploymentId,
            String systemPrompt, boolean files, int modelTimeoutMs)
            throws Exception {
        var deployment = resources.currentResource(owner, "deployment", deploymentId);
        var definition =
                JSON.createObjectNode()
                        .put("schemaVersion", "agent-definition/1")
                        .put("name", identity.name)
                        .put("entryMemberKey", "main");
        definition.putObject("limits").put("maxIterations", files ? 8 : 1).put("timeoutMs", modelTimeoutMs);
        var member =
                definition
                        .putArray("members")
                        .addObject()
                        .put("key", "main")
                        .put("name", identity.name)
                        .put("systemPrompt", systemPrompt.strip());
        member.putObject("model")
                .put("id", deploymentId)
                .put("revision", deployment.path("revision").asText());
        member.putObject("parameters");
        member.putArray("skills");
        member.putArray("mcpBindings");
        member.putArray("allowTargets");
        var frozen = resources.freezeDefinition(owner, definition);
        return JSON.createObjectNode()
                .put("id", identity.id)
                .put("revision", 1)
                .put("contentSha256", hash(JSON.writeValueAsString(frozen)))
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
