package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.*;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.execution.BuilderRunRecords;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.BuilderStore.Lease;
import io.agentstudio.platform.persistence.UserModelDefaults;
import io.agentstudio.platform.resources.SkillBuilderApi;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;
import java.util.function.Consumer;

public final class AgentBuilderApi {
    private static final ContractValidator COMMAND =
            new ContractValidator("agent-builder.v1.schema.json");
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

    private void requireSessionRuntime() {
        if (sandboxRequired && (apps.execution == null || !apps.execution.isolatedSessions()))
            throw fail(503, "BUILDER_SESSION_SANDBOX_UNAVAILABLE");
    }

    private BuilderCatalog catalog(Accounts.Actor actor) throws Exception {
        var catalog = BuilderCatalog.load(apps.resources, actor);
        var knowledge = apps.store.knowledge();
        return knowledge == null ? catalog : catalog.withKnowledge(knowledge.catalog(actor.principal()));
    }

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws Exception {
        String root = "/api/agent-builder/", path = exchange.getRequestURI().getPath();
        if (!path.startsWith(root)) return null;
        String route = path.substring(root.length()), method = exchange.getRequestMethod();
        if (route.equals("builtin") || route.equals("sessions")) {
            if (!method.equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
            return HttpApi.ok(index(actor, route.equals("builtin")));
        }
        if (!route.matches("sessions/[0-9a-fA-F-]{36}"))
            throw fail(404, "BUILDER_SESSION_NOT_FOUND");
        String id = RequestFields.uuid(route.substring("sessions/".length()));
        return switch (method) {
            case "GET" -> HttpApi.ok(store.get(actor.principal(), id));
            case "POST" -> {
                var headers = exchange.getRequestHeaders();
                var key = RequestFields.requestKey(headers.getFirst("Idempotency-Key"));
                var body = HttpApi.body(exchange, 4 << 20);
                if (Set.of("start", "message").contains(body.path("action").asText())
                        && HttpApi.acceptsEvents(headers))
                    yield HttpApi.ok(new BuilderEventStream(actor.principal(),
                            (delta, progress) -> command(actor, id, key, body, delta, progress)));
                yield HttpApi.ok(command(actor, id, key, body));
            }
            default -> throw fail(405, "METHOD_NOT_ALLOWED");
        };
    }

    ObjectNode index(Accounts.Actor actor, boolean builtin) throws Exception {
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
            var home = definition("Agent 创建助手", "1.0", BuilderProposal.PROMPT,
                    "查询当前工作空间的可用模型和资源", "提出草稿修改", "按会话权限确认修改",
                    "撤销修改", "由用户确认保存 Agent");
            // Keep the original flat response for clients showing only the homepage assistant.
            output.setAll(home);
            output.putArray("agents")
                    .add(home.put("id", "agent-builder"))
                    .add(definition("Skill 创建助手", "1.0", SkillBuilderApi.systemPrompt(),
                            "整理上传的物料", "生成 SKILL.md 和配套文件", "提出草稿修改")
                            .put("id", "skill-builder"))
                    .add(definition("卡片设计助手", "1.0", A2uiCardsApi.systemPrompt())
                            .put("id", "a2ui-builder"))
                    .add(definition(EvaluationAgent.SEED_NAME, EvaluationAgent.VERSION,
                            evaluation.seedPrompt()).put("id", "evaluation-seed"))
                    .add(definition(EvaluationAgent.NAME, EvaluationAgent.VERSION,
                            evaluation.judgePrompt()).put("id", "evaluation"));
            output.set("activity", store.activity(actor.principal()));
        } else {
            output.set("items", node(store.list(actor.principal())));
            output.put("preference", store.preference(actor.principal()));
        }
        return output;
    }

    private static ObjectNode definition(String name, String version, String prompt, String... tools) {
        var item = JSON.createObjectNode().put("name", name).put("engine", "AgentScope")
                .put("version", version).put("systemPrompt", prompt);
        item.set("tools", node(List.of(tools)));
        return item;
    }

    JsonNode command(Accounts.Actor actor, String id, String key, JsonNode body) throws Exception {
        return command(actor, id, key, body, null, null);
    }

    private JsonNode command(Accounts.Actor actor, String id, String key, JsonNode body,
                             Consumer<String> delta, Consumer<JsonNode> progress) throws Exception {
        if (!COMMAND.valid(body)) throw fail(400, "INVALID_BUILDER_COMMAND");
        var p = actor.principal();
        String action = body.path("action").asText();
        boolean fileAccess = body.has("fileAccess") || body.has("attachments");
        if (fileAccess) apps.runtime();
        var files = fileAccess ? apps.execution.files(body) : null;
        String digest = hash(JSON.writeValueAsString(JSON.convertValue(body, Object.class)));
        Lease lease = store.begin(p, id, body.path("revision").asLong(), key, digest, action);
        if (lease.replay() != null) return lease.replay();
        try {
            var records = new BuilderRunRecords(progress);
            if (action.equals("start") || action.equals("message")) {
                requireSessionRuntime();
                records.accepted(lease.startedAt());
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
                CreationExecution.retainMemberBindings(edited.path("execution"), s.at("/draft/execution"));
                s.set("draft", edited);
                s.remove("undo");
            }
            CreationExecution.normalizeBuilder((ObjectNode) s.get("draft"));
            switch (action) {
                case "start", "message" -> {
                    apps.runtime();
                    var catalog = catalog(actor);
                    records.catalog(catalog.referencesFor(s.path("draft")));
                    if (action.equals("start")) {
                        if (catalog.roleGateway() && !s.at("/draft/execution").has("modelRoles"))
                            ((ObjectNode) s.at("/draft/execution")).putObject("modelRoles").put("decisionType", "llm");
                        String initial = catalog.availableModel(defaults.get(p), s.path("draft"));
                        if (initial != null)
                            ((ObjectNode) s.get("draft")).put("deploymentId", initial);
                    }
                    String input = body.path("input").asText().strip();
                    String context = BuilderProposal.context(s, catalog, input);
                    if (files != null) records.files(id, files);
                    var result =
                            apps.execution
                                    .builderRuntime(apps.resources)
                                    .generate(
                                            actor,
                                            s.path("builderDeploymentId").asText(),
                                            BuilderProposal.PROMPT,
                                            context,
                                            RequestFields.versionId(actor, key, body),
                                            delta,
                                            records);
                    BuilderProposal.propose(s, catalog, input, result);
                    catalog.describe(s.path("draft"));
                    var turns = s.withArray("turns");
                    records.validated((ObjectNode) turns.get(turns.size() - 1));
                }
                case "edit" -> catalog(actor).describe(s.path("draft"));
                case "mode" -> s.set("mode", body.get("mode"));
                case "approve", "reject", "undo" -> {
                    BuilderProposal.decide(s, action);
                    if (!action.equals("reject"))
                        catalog(actor).describe(s.path("draft"));
                }
                case "save" -> {
                    return save(actor, lease, s);
                }
                default -> throw fail(400, "INVALID_BUILDER_COMMAND");
            }
            store.complete(p, lease, s, body.has("mode"));
            return s;
        } catch (Exception error) {
            Failure failure =
                    error instanceof Failure f ? f : fail(500, "BUILDER_OPERATION_FAILED");
            store.failOperation(p, lease, failure.status, failure.getMessage());
            throw error;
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
                        .put("systemPrompt", "");
        draft.putArray("skillVersionIds");
        draft.putArray("mcpConnectionIds");
        draft.putArray("memoryResourceIds");
        draft.set("execution", CreationExecution.defaults());
        return session;
    }

    private JsonNode save(Accounts.Actor actor, Lease lease, ObjectNode s) throws Exception {
        var draft = s.path("draft");
        String name = required(draft, "name", 80);
        if (!draft.hasNonNull("deploymentId") && !draft.at("/execution/modelRoles").isObject())
            throw fail(409, "BUILDER_MODEL_UNAVAILABLE");
        catalog(actor).describe(draft);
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
        var execution = (ObjectNode) draft.path("execution").deepCopy();
        var resources = execution.putObject("resources");
        BuilderCatalog.TYPES.forEach(
                (field, type) -> {
                    if (!field.equals("deploymentId")) resources.set(type, draft.get(field));
                });
        creation.set("execution", execution);
        var legacy = apps.definitions.initial(creation);
        var existing = s.path("application");
        if (s.has("application"))
            CreationExecution.retainDelegations(legacy, existing.at("/draft/definition"));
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
