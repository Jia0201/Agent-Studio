package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.*;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.execution.BuilderObservation;
import io.agentstudio.platform.execution.BuilderRunRecords;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.BuilderStore.Lease;
import io.agentstudio.platform.persistence.UserModelDefaults;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.DirectoryPageSize;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;
import java.util.function.Consumer;

public final class AgentBuilderApi {
    private static final ContractValidator COMMAND =
            new ContractValidator("agent-builder.v1.schema.json");
    private static final ContractValidator QUEUE_COMMAND =
            new ContractValidator("agent-builder.v1.schema.json", "queueCommand");
    private static final ContractValidator FOLLOW =
            new ContractValidator("agent-builder.v1.schema.json", "follow");
    private final BuilderOperationSignals signals = new BuilderOperationSignals();
    private final AgentApplicationsApi apps;
    private final BuilderStore store;
    private final UserModelDefaults defaults;
    private final String defaultModel;
    private final boolean sandboxRequired;
    private final EvaluationConfiguration evaluation;

    public AgentBuilderApi(AgentApplicationsApi apps, String defaultModel) {
        this(apps, defaultModel, false);
    }

    public AgentBuilderApi(AgentApplicationsApi apps, String defaultModel, boolean sandboxRequired) {
        this(apps, defaultModel, sandboxRequired, EvaluationConfiguration.from(Map.of()));
    }

    public AgentBuilderApi(AgentApplicationsApi apps, String defaultModel, boolean sandboxRequired,
            EvaluationConfiguration evaluation) {
        this.evaluation = evaluation;
        this.sandboxRequired = sandboxRequired || (apps.execution != null && apps.execution.isolatedSessions());
        this.apps = apps;
        this.store = new BuilderStore(apps.resources.db);
        this.defaults = new UserModelDefaults(apps.resources.db);
        this.defaultModel = defaultModel;
    }

    private void requireBuilderGateway() {
        if (sandboxRequired && (apps.execution == null || !apps.execution.isolatedSessions()))
            throw fail(503, "BUILDER_SESSION_SANDBOX_UNAVAILABLE");
        if (apps.execution == null || !apps.execution.scopedGatewayConfigured() || !apps.execution.pushesTurns())
            throw fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
    }

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws Exception {
        String root = "/api/agent-builder/", path = exchange.getRequestURI().getPath();
        if (!path.startsWith(root)) return null;
        String route = path.substring(root.length()), method = exchange.getRequestMethod();
        if (route.startsWith(BuiltinActivityRequest.PREFIX)) {
            if (!method.equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
            exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
            return HttpApi.ok(BuiltinActivityRequest.read(actor, apps.resources.db,
                    route.substring(BuiltinActivityRequest.PREFIX.length()), exchange.getRequestURI().getRawQuery()));
        }
        if (route.equals("sessions/history") || route.matches("sessions/[0-9a-fA-F-]{36}/debug(?:/steps)?")) {
            if (!method.equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
            exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
            var owner = actor.memberPrincipal();
            var query = HttpApi.query(exchange.getRequestURI().getRawQuery());
            if (route.endsWith("/steps")) {
                if (!query.keySet().equals(Set.of("runId"))) throw fail(400, "INVALID_QUERY");
                String session = RequestFields.uuid(route.split("/")[1]);
                String runId = RequestFields.uuid(query.get("runId"));
                if (!runId.equalsIgnoreCase(query.get("runId"))) throw fail(400, "INVALID_IDENTIFIER");
                var turn = store.readRunSteps(owner, session, runId);
                return HttpApi.ok(BuilderObservation.debugSteps(owner, session, turn));
            }
            if (route.endsWith("/debug")) {
                if (!query.isEmpty()) throw fail(400, "INVALID_QUERY");
                String session = RequestFields.uuid(route.split("/")[1]);
                return HttpApi.ok(BuilderObservation.debug(owner, session, store.readTurns(owner, session)));
            }
            if (!Set.of("page", "pageSize").containsAll(query.keySet())) throw fail(400, "INVALID_QUERY");
            String page = query.getOrDefault("page", "1");
            String size = query.getOrDefault("pageSize", DirectoryPageSize.DEFAULT_TEXT);
            if (!page.matches("[1-9][0-9]{0,4}|100000") || !Set.of("12", "24", "48").contains(size))
                throw fail(400, "INVALID_PAGINATION");
            return HttpApi.ok(store.history(owner, Integer.parseInt(page), Integer.parseInt(size)));
        }
        if (route.equals("builtin") || route.equals("sessions")) {
            if (!method.equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
            if (route.equals("builtin")) return HttpApi.ok(index(actor, true));
            var query = HttpApi.query(exchange.getRequestURI().getRawQuery());
            String includeHistory = query.getOrDefault("includeHistory", "true");
            if (!Set.of("queuePage", "queuePageSize", "includeHistory").containsAll(query.keySet())
                    || !Set.of("true", "false").contains(includeHistory))
                throw fail(400, "INVALID_QUERY");
            String page = query.getOrDefault("queuePage", "1");
            String size = query.getOrDefault("queuePageSize", DirectoryPageSize.DEFAULT_TEXT);
            if (!page.matches("[1-9][0-9]{0,4}|100000") || !Set.of("12", "24", "48").contains(size))
                throw fail(400, "INVALID_PAGE_CURSOR");
            return HttpApi.ok(index(actor, false, Integer.parseInt(page), Integer.parseInt(size),
                    "true".equals(includeHistory)));
        }
        if (!route.matches("sessions/[0-9a-fA-F-]{36}(/queue)?"))
            throw fail(404, "BUILDER_SESSION_NOT_FOUND");
        String id = RequestFields.uuid(route.split("/")[1]);
        if (route.endsWith("/queue")) {
            if (!method.equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
            String key =
                    queueId(
                            RequestFields.requestKey(
                                    exchange.getRequestHeaders().getFirst("Idempotency-Key")));
            queue(actor, id, key, HttpApi.body(exchange, 4 << 20));
            return HttpApi.ok(Map.of("id", key));
        }
        return switch (method) {
            case "GET" -> HttpApi.ok(snapshot(actor, id));
            case "POST" -> {
                var headers = exchange.getRequestHeaders();
                var body = HttpApi.body(exchange, 4 << 20);
                if ("follow".equals(body.path("action").asText())) {
                    if (!HttpApi.acceptsEvents(headers) || !FOLLOW.valid(body))
                        throw fail(400, "INVALID_BUILDER_COMMAND");
                    var owner = actor.principal();
                    String running = body.get("runningKey").asText();
                    int waitMs = body.get("waitMs").intValue();
                    yield HttpApi.ok(new BuilderEventStream(owner, (delta, progress) ->
                            signals.follow(owner, id, running, waitMs, () -> snapshot(actor, id))));
                }
                var key = RequestFields.requestKey(headers.getFirst("Idempotency-Key"));
                if (Set.of("start", "message", "dispatch").contains(body.path("action").asText())
                        && HttpApi.acceptsEvents(headers))
                    yield HttpApi.ok(
                            new BuilderEventStream(
                                    actor.principal(),
                                    (delta, progress) ->
                                            command(actor, id, key, body, delta, progress)));
                yield HttpApi.ok(command(actor, id, key, body));
            }
            default -> throw fail(405, "METHOD_NOT_ALLOWED");
        };
    }

    private ObjectNode snapshot(Accounts.Actor actor, String id) throws Exception {
        var result = store.snapshot(actor.principal(), id);
        if (result.path("revision").asInt() == 0) result.setAll(start(id, result));
        result.remove("runtimeBinding");
        return result;
    }

    private static JsonNode visible(JsonNode state) {
        if (!(state instanceof ObjectNode object) || !object.has("runtimeBinding")) return state;
        return object.deepCopy().without("runtimeBinding");
    }

    private static String queueId(String key) {
        String id = RequestFields.uuid(key);
        if (!id.equals(key)) throw fail(400, "INVALID_IDENTIFIER");
        return id;
    }

    private ArrayNode files(JsonNode body) throws Exception {
        if (!body.has("fileAccess") && !body.has("attachments")) return null;
        apps.runtime();
        return apps.execution.files(body);
    }

    void queue(Accounts.Actor actor, String id, String key, JsonNode body) throws Exception {
        if (!QUEUE_COMMAND.valid(body)) throw fail(400, "INVALID_BUILDER_COMMAND");
        var owner = actor.memberPrincipal();
        switch (body.path("action").asText()) {
            case "remove" -> store.removeQueued(owner, id, key);
            case "retry" ->
                    store.retryQueued(
                            owner, id, RequestFields.uuid(body.get("previous").asText()), key);
            case "start", "message" -> {
                files(body);
                store.enqueue(owner, id, key, body);
            }
            default -> throw fail(400, "INVALID_BUILDER_COMMAND");
        }
    }

    ObjectNode index(Accounts.Actor actor, boolean builtin) throws Exception {
        return index(actor, builtin, 1, DirectoryPageSize.DEFAULT, true);
    }

    private ObjectNode index(Accounts.Actor actor, boolean builtin, int page, int size, boolean includeHistory)
            throws Exception {
        if (builtin && !actor.platformAdmin()) throw fail(403, "PLATFORM_ADMIN_REQUIRED");
        var catalog = BuilderCatalog.modelsOnly(apps.resources, actor);
        var output = JSON.createObjectNode();
        output.put("sandboxMode", sandboxRequired ? "required"
                : apps.execution != null && apps.execution.scopedSessions() ? "execution" : "off");
        output.set("models", catalog.models);
        output.put(
                "defaultDeploymentId",
                catalog.recommendedModel(defaults.get(actor.principal()), defaultModel));
        if (builtin) {
            BuiltinAgentDirectory.addDefinitions(output, evaluation);
            output.set("activity", store.activity(actor.principal()));
        } else {
            apps.builders.catalog(actor, output.path("defaultDeploymentId").textValue());
            output.set("items", includeHistory ? node(store.list(actor.principal())) : JSON.createArrayNode());
            output.put("persistentQueue", true);
            var queued = store.queuedSessions(actor.principal(), page, size);
            output.set("queuedSessions", queued.items());
            output.put("queueHasNext", queued.hasNext());
            output.put("preference", store.preference(actor.principal()));
        }
        return output;
    }

    JsonNode command(Accounts.Actor actor, String id, String key, JsonNode body) throws Exception {
        return command(actor, id, key, body, null, null);
    }

    private JsonNode command(
            Accounts.Actor actor,
            String id,
            String key,
            JsonNode body,
            Consumer<String> delta,
            Consumer<JsonNode> progress)
            throws Exception {
        if (!COMMAND.valid(body)) throw fail(400, "INVALID_BUILDER_COMMAND");
        var p = actor.memberPrincipal();
        boolean dispatch = "dispatch".equals(body.path("action").asText());
        String digest = hash(JSON.writeValueAsString(JSON.convertValue(body, Object.class)));
        if (dispatch) {
            if (!key.startsWith(BuilderStore.DISPATCH_PREFIX))
                throw fail(400, "INVALID_BUILDER_COMMAND");
            queueId(key.substring(BuilderStore.DISPATCH_PREFIX.length()));
        }
        var enqueue = body.get("enqueue");
        var files = files(enqueue == null ? body : enqueue);
        long revision = body.path("revision").asLong();
        Lease lease =
                dispatch
                        ? store.claim(p, id, revision, key, digest, enqueue)
                        : store.begin(p, id, revision, key, digest, body.path("action").asText());
        if (lease.replay() != null) return visible(lease.replay());
        var records = BuilderRunRecords.forAgent(progress);
        String action = lease.action();
        try {
            if (dispatch) {
                ObjectNode stored = lease.queuedCommand().deepCopy();
                stored.set("revision", body.get("revision"));
                if (body.has("draft")) stored.set("draft", body.get("draft"));
                if (!action.equals(stored.path("action").asText()) || !COMMAND.valid(stored))
                    throw fail(409, "BUILDER_QUEUE_CHANGED");
                body = stored;
                if (enqueue == null) files = files(body);
            }
            if (action.equals("start") || action.equals("message")) {
                records.accepted(lease.startedAt());
                requireBuilderGateway();
            }
            var s = lease.state() == null ? start(id, body) : (ObjectNode) lease.state().deepCopy();
            s.put("lastRequestKey", key).put("revision", lease.revision() + 1);
            if (s.has("pending") && !Set.of("approve", "reject").contains(action))
                throw fail(409, "BUILDER_PENDING_CONFIRMATION");
            if (body.has("draft")) {
                ObjectNode edited = body.get("draft").deepCopy();
                if (!edited.has("execution") && s.path("draft").has("execution"))
                    edited.set("execution", s.at("/draft/execution"));
                if (!edited.has("runtime") && s.path("draft").has("runtime"))
                    edited.set("runtime", s.at("/draft/runtime"));
                if (!edited.has("knowledgeBindings") && s.path("draft").has("knowledgeBindings"))
                    edited.set("knowledgeBindings", s.at("/draft/knowledgeBindings"));
                if (!edited.has("a2uiEnabled") && s.path("draft").has("a2uiEnabled"))
                    edited.set("a2uiEnabled", s.at("/draft/a2uiEnabled"));
                if (!edited.has("a2uiCardIds") && s.path("draft").has("a2uiCardIds"))
                    edited.set("a2uiCardIds", s.at("/draft/a2uiCardIds"));
                edited.remove("memoryResourceIds");
                CreationExecution.retainMemberBindings(
                        edited.path("execution"), s.at("/draft/execution"));
                s.set("draft", edited);
                s.remove("undo");
            }
            CreationExecution.normalizeBuilder((ObjectNode) s.get("draft"));
            switch (action) {
                case "start", "message" -> {
                    String input = body.path("input").asText().strip();
                    if (action.equals("message")) records.resumeDraft(s);
                    if (files != null) records.files(id, files);
                    var result = apps.execution.builderRuntime(apps.resources).generateAgent(
                            actor, s.path("builderDeploymentId").asText(), BuilderProposal.systemPrompt(),
                            input, RequestFields.versionId(actor, key, body), delta, records);
                    if (action.equals("start")) {
                        String initial = defaults.get(p);
                        if (initial != null)
                            ((ObjectNode) s.get("draft")).put("deploymentId", initial);
                    }
                    BuilderProposal.propose(s, input, result);
                    var turns = s.withArray("turns");
                    records.validated((ObjectNode) turns.get(turns.size() - 1));
                    records.bind(s);
                }
                case "edit" -> { /* The draft was merged above. */ }
                case "mode" -> s.set("mode", body.get("mode"));
                case "approve", "reject", "undo" -> BuilderProposal.decide(s, action);
                case "save" -> {
                    return visible(save(actor, lease, s));
                }
                default -> throw fail(400, "INVALID_BUILDER_COMMAND");
            }
            store.complete(p, lease, s, body.has("mode"));
            records.committed(s);
            return visible(s);
        } catch (Exception error) {
            Failure failure =
                    error instanceof Failure f ? f : fail(500, "BUILDER_OPERATION_FAILED");
            try {
                // The revision and pending key must still belong to this command. If COMMIT
                // succeeded but its acknowledgement was lost, keep the persisted chat usable.
                store.failOperation(p, lease, failure.status, failure.getMessage());
                records.discardUncommitted();
            } catch (Exception cleanup) {
                error.addSuppressed(cleanup);
                org.slf4j.LoggerFactory.getLogger(AgentBuilderApi.class)
                        .warn("builder_cleanup_unconfirmed operation=fail_command");
            }
            throw error;
        } finally {
            signals.completed(p, id, key);
        }
    }

    static ObjectNode start(String id, JsonNode command) {
        var session =
                JSON.createObjectNode()
                        .put("id", id)
                        .put("mode", command.path("mode").asText())
                        .put("builderDeploymentId", command.path("builderDeploymentId").asText());
        session.putArray("turns");
        var draft =
                session.putObject("draft")
                        .put("runtime", "agentscope")
                        .put("name", "")
                        .putNull("deploymentId")
                        .put("systemPrompt", "")
                        .put("a2uiEnabled", false);
        draft.putArray("skillVersionIds");
        draft.putArray("mcpConnectionIds");
        draft.putArray("a2uiCardIds");
        draft.set("execution", CreationExecution.defaults());
        return session;
    }

    private JsonNode save(Accounts.Actor actor, Lease lease, ObjectNode s) throws Exception {
        var draft = s.path("draft");
        String name = required(draft, "name", 80);
        if (!draft.hasNonNull("deploymentId") && apps.resources.sessionMode != SessionMode.EXECUTION)
            throw fail(409, "BUILDER_MODEL_UNAVAILABLE");
        if (draft.equals(s.get("saved"))) throw fail(409, "BUILDER_NO_CHANGES");
        String goal = s.at("/turns/0/input").asText();
        boolean single = draft.at("/execution/collaboration").asText().equals("single");
        var creation =
                JSON.createObjectNode()
                        .put("name", name)
                        .put("kind", single ? "single" : "multi")
                        .put("templateKey", single ? "single" : "supervisor");
        if (draft.has("runtime")) creation.set("runtime", draft.get("runtime"));
        creation.set("systemPrompt", draft.get("systemPrompt"));
        creation.set("deploymentId", draft.get("deploymentId"));
        if (draft.has("knowledgeBindings"))
            creation.set("knowledgeBindings", draft.get("knowledgeBindings"));
        if (draft.has("a2uiEnabled"))
            creation.set("a2uiEnabled", draft.get("a2uiEnabled"));
        if (draft.has("a2uiCardIds"))
            creation.set("a2uiCardIds", draft.get("a2uiCardIds"));
        var execution = (ObjectNode) draft.path("execution").deepCopy();
        var resources = execution.putObject("resources");
        resources.set("skill", draft.get("skillVersionIds"));
        resources.set("mcp", draft.get("mcpConnectionIds"));
        creation.set("execution", execution);
        var legacy = apps.definitions.initial(creation);
        var existing = s.path("application");
        if (s.has("application")) {
            var previous = existing.at("/draft/definition");
            CreationExecution.retainDelegations(legacy, previous);
            if (previous.has("sandbox")) legacy.set("sandbox", previous.get("sandbox").deepCopy());
        } else {
            LegacyDefinitions.initializeSandbox(legacy);
        }
        String key = hash("agent-builder/" + lease.id() + "/" + lease.key());
        var canonical =
                apps.definitions.canonical(
                        actor, name, goal, legacy, RequestFields.versionId(actor, key, legacy));
        var owner = actor.principal();
        apps.store.save(
                owner,
                existing.at("/application/id").asText(null),
                s.has("application") ? existing.at("/draft/revision").asLong() : null,
                key,
                canonical,
                (connection, saved) -> {
                    CreationExecution.applySavedModels(saved.path("definition"), legacy, draft);
                    var detail = s.putObject("application");
                    detail.set("application", AgentApplicationsApi.summary(saved));
                    detail.putObject("draft")
                            .put("applicationId", saved.path("id").asText())
                            .put("revision", saved.path("revision").asLong())
                            .put("schemaVersion", "agent-contract/0.1.0")
                            .put("definitionHash", saved.path("contentSha256").asText())
                            .put("updatedAt", saved.path("createdAt").asText())
                            .set("definition", legacy);
                    s.set("saved", draft.deepCopy());
                    s.remove("undo");
                    store.complete(connection, owner, lease, s, false);
                });
        // Do not read the latest session here. Another turn may have completed since commit.
        return s;
    }
}
