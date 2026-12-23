package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.resources.AgentModelEndpoint;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RuntimePolicy;

import java.util.*;
import java.util.regex.Pattern;

/** Short references are local to one prompt. Never expose manifests, endpoints or credentials. */
final class BuilderCatalog {
    private static final List<String> RUNTIMES = List.of("agentscope", "pi", "google-adk");
    static final List<String> MODEL_ROLES = List.of("decisionDeploymentId", "orchestrationDeploymentId");
    static final Map<String, String> TYPES =
            Map.of(
                    "deploymentId",
                    "model",
                    "skillVersionIds",
                    "skill",
                    "mcpConnectionIds",
                    "mcp",
                    "memoryResourceIds",
                    "memory");
    final ArrayNode models = JSON.createArrayNode();
    final ObjectNode references = JSON.createObjectNode();
    final ObjectNode resourceHints = JSON.createObjectNode();
    private static final Pattern TOOL_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,79}");
    // Drop suspect free text as a whole, including when a sensitive value spans the excerpt boundary.
    private static final Pattern PRIVATE_METADATA =
            Pattern.compile(
                    "(?i)://|www\\.|(?:^|\\s)(?:/|[a-z]:\\\\)|\\b(?:bearer\\s|authorization\\b|"
                            + "sk-|gh[pousr]_|eyJ[\\w-]+\\.|AKIA[A-Z0-9]{16})|-----BEGIN |"
                            + "(?:api[-_ ]?key|token|secret|password|密码|密钥)\\s*[=:：]|"
                            + "[A-Za-z0-9]{32,}");
    private final Map<String, String> ids = new HashMap<>();
    private final Map<String, String> aliases = new HashMap<>();
    // A null protocol is a valid legacy Chat Completions base URL.
    private final Map<String, String> modelProtocols = new HashMap<>();
    private final SessionMode sessionMode;

    boolean roleGateway() {
        return sessionMode == SessionMode.EXECUTION;
    }

    BuilderCatalog withKnowledge(JsonNode bases) {
        for (var base : bases)
            add("knowledge", knowledgeKey(base), base.path("name").asText());
        return this;
    }

    private static String knowledgeKey(JsonNode pin) {
        return pin.path("id").asText() + "/" + pin.path("revision").asText();
    }

    ObjectNode knowledgePin(String ref) {
        String key = resolve("knowledge", ref);
        int split = key.indexOf('/');
        return JSON.createObjectNode().put("id", key.substring(0, split))
                .put("revision", key.substring(split + 1));
    }

    static BuilderCatalog load(Resources resources, Accounts.Actor actor) throws Exception {
        return new BuilderCatalog(
                resources.privateLists(
                        WorkspaceScope.member(actor),
                        "provider",
                        "credential",
                        "deployment",
                        "agent-resource"), resources.sessionMode);
    }

    static BuilderCatalog modelsOnly(Resources resources, Accounts.Actor actor) throws Exception {
        return new BuilderCatalog(
                resources.privateLists(
                        WorkspaceScope.member(actor), "provider", "credential", "deployment"),
                resources.sessionMode);
    }

    String availableModel(String id) {
        return id != null && aliases.containsKey("model" + id) ? id : null;
    }

    boolean usesResponses(String id) {
        return "openai-responses".equals(modelProtocols.get(aliases.get("model" + id)));
    }

    String availableModel(String id, JsonNode draft) {
        if (availableModel(id) == null) return null;
        String ref = aliases.get("model" + id);
        return RuntimePolicy.supportsProtocol(draft, modelProtocols.get(ref), sessionMode) ? id : null;
    }

    // Keep aliases stable when filtering. The builder's independent model can still use any
    // available AgentScope route, even when it cannot be selected for the target application.
    ObjectNode referencesFor(JsonNode draft) {
        var result = references.deepCopy();
        modelProtocols.forEach((ref, protocol) -> {
            if (!RuntimePolicy.supportsProtocol(draft, protocol, sessionMode)) result.remove(ref);
        });
        return result;
    }

    String resolveModel(String ref, JsonNode draft) {
        String id = resolve("model", ref);
        if (!RuntimePolicy.supportsProtocol(draft, modelProtocols.get(ref), sessionMode))
            throw fail(502, "BUILDER_INVALID_PROPOSAL");
        return id;
    }

    String recommendedModel(String preference, String configured) {
        String personal = availableModel(preference);
        if (personal != null) return personal;
        for (var model : models) {
            if (configured == null
                    ? models.size() == 1
                    : configured.equals(model.path("model").asText()))
                return model.path("id").asText();
        }
        return null;
    }

    BuilderCatalog(Map<String, List<JsonNode>> items) {
        this(items, SessionMode.OFF);
    }

    BuilderCatalog(Map<String, List<JsonNode>> items, SessionMode sessionMode) {
        this.sessionMode = sessionMode;
        var providers = new HashMap<String, JsonNode>();
        var credentials = new HashMap<String, String>();
        for (var p : items.get("provider"))
            if (p.path("enabled").asBoolean(true)) providers.put(p.path("id").asText(), p);
        for (var c : items.get("credential"))
            if (c.path("enabled").asBoolean() && !c.path("revoked").asBoolean())
                credentials.put(c.path("id").asText(), c.path("providerId").asText());
        for (var m : items.get("deployment")) {
            String provider = m.path("providerId").asText();
            if (!m.path("enabled").asBoolean(true)
                    || !providers.containsKey(provider)
                    || !AgentModelEndpoint.supports(providers.get(provider), m.path("config"))
                    || !provider.equals(credentials.get(m.path("credentialId").asText()))) continue;
            for (var op : m.at("/config/capabilities/operations")) {
                if (!op.asText().equals("chat")) continue;
                String model = m.at("/config/model").asText(),
                        name = m.path("name").asText(),
                        id = m.path("id").asText();
                String protocol = AgentModelEndpoint.pinProtocol(providers.get(provider), m.path("config"));
                var item = models.addObject().put("id", id).put("name", name).put("model", model);
                var runtimes = item.putArray("runtimes");
                for (String runtime : RUNTIMES) {
                    if (RuntimePolicy.supportsProtocol(
                            JSON.createObjectNode().put("runtime", runtime), protocol, sessionMode))
                        runtimes.add(runtime);
                }
                modelProtocols.put(add("model", id, name + " (" + model + ")"), protocol);
                break;
            }
        }
        for (var r : items.getOrDefault("agent-resource", List.of())) {
            String type = r.path("type").asText();
            if (!Set.of("skill", "mcp", "memory").contains(type)) continue;
            String id = r.path(type.equals("memory") ? "id" : "versionId").asText();
            String ref = add(type, id, r.path("name").asText());
            addResourceHint(ref, type, r.path("manifest"));
        }
    }

    private String add(String type, String id, String name) {
        String alias = type + (ids.size() + 1);
        ids.put(alias, id);
        aliases.put(type + id, alias);
        references.put(alias, PRIVATE_METADATA.matcher(name).find() ? "名称已隐藏" : name);
        return alias;
    }

    // Project only discovery metadata. Never copy a manifest, tool schema, memory or skill body.
    private void addResourceHint(String ref, String type, JsonNode manifest) {
        if ("skill".equals(type)) {
            var description = manifest.get("description");
            if (description == null || !description.isTextual()) return;
            String value = description.textValue();
            if (value.isBlank() || value.length() > 500 || PRIVATE_METADATA.matcher(value).find())
                return;
            value = value.strip().replaceAll("\\s+", " ");
            if (value.codePointCount(0, value.length()) > 160)
                value = value.substring(0, value.offsetByCodePoints(0, 159)) + "…";
            resourceHints.putObject(ref).put("description", value);
        } else if ("mcp".equals(type)) {
            var allowed = manifest.path("allowedTools");
            if (!allowed.isArray() || allowed.isEmpty() || allowed.size() > 32) return;
            var tools = JSON.createArrayNode();
            for (var tool : allowed) {
                if (tool.isTextual()
                        && TOOL_NAME.matcher(tool.textValue()).matches()
                        && !PRIVATE_METADATA.matcher(tool.textValue()).find())
                    tools.add(tool.textValue());
            }
            if (tools.isEmpty()) return;
            var hint = resourceHints.putObject(ref);
            hint.set("allowedTools", tools);
            if (manifest.path("readOnly").isBoolean())
                hint.put("readOnly", manifest.path("readOnly").booleanValue());
        }
    }

    String alias(String type, String id) {
        String alias = aliases.get(type + id);
        if (alias == null)
            throw fail(
                    409,
                    type.equals("model")
                            ? "BUILDER_MODEL_UNAVAILABLE"
                            : "BUILDER_RESOURCE_UNAVAILABLE");
        return alias;
    }

    String resolve(String type, String alias) {
        if (!alias.startsWith(type) || !ids.containsKey(alias))
            throw fail(502, "BUILDER_INVALID_PROPOSAL");
        return ids.get(alias);
    }

    private ArrayNode resourceAliases(String field, JsonNode ids) {
        var array = JSON.createArrayNode();
        for (var id : ids) array.add(alias(TYPES.get(field), id.asText()));
        return array;
    }

    private void describeModel(ObjectNode target, JsonNode draft, String id) {
        String ref = alias("model", id);
        if (RuntimePolicy.supportsProtocol(draft, modelProtocols.get(ref), sessionMode)) {
            target.put("deploymentId", ref);
        } else {
            // Existing incompatible selections must remain editable without making their alias
            // a valid choice for a new proposal or silently falling back to the builder model.
            target.putNull("deploymentId").put("modelIncompatible", true);
        }
    }

    ObjectNode describe(JsonNode draft) {
        var safe =
                JSON.createObjectNode()
                        .put("name", draft.path("name").asText())
                        .put("systemPrompt", draft.path("systemPrompt").asText());
        if (draft.has("runtime")) {
            String runtime = draft.path("runtime").asText();
            if (!RUNTIMES.contains(runtime))
                throw fail(400, "INVALID_BUILDER_COMMAND");
            safe.put("runtime", runtime);
        }
        if (draft.hasNonNull("deploymentId"))
            describeModel(safe, draft, draft.path("deploymentId").asText());
        for (var field : TYPES.keySet()) {
            if (field.equals("deploymentId")) continue;
            safe.set(field, resourceAliases(field, draft.path(field)));
        }
        if (draft.has("knowledgeBindings")) {
            var bindings = safe.putArray("knowledgeBindings");
            var seen = new HashSet<String>();
            for (var pin : draft.path("knowledgeBindings")) {
                if (!draft.at("/execution/leader").asText("").isEmpty())
                    throw fail(422, "KNOWLEDGE_ENTRY_MEMBER_ONLY");
                if (!seen.add(pin.path("id").asText()))
                    throw fail(400, "DUPLICATE_RESOURCE_BINDING");
                bindings.add(alias("knowledge", knowledgeKey(pin)));
            }
        }
        if (draft.has("execution")) {
            var execution = CreationExecution.complete(draft.get("execution"));
            // Resource aliases are supplied above. Never forward opaque binding/model IDs.
            execution.remove("resources");
            if (execution.get("modelRoles") instanceof ObjectNode roles) {
                if (!roleGateway()) throw fail(422, "MODEL_ROLES_REQUIRE_EXECUTION");
                for (String field : MODEL_ROLES) {
                    if (!roles.hasNonNull(field)) continue;
                    String id = roles.get(field).asText();
                    String ref = alias("model", id);
                    if (availableModel(id, draft) != null) roles.put(field, ref);
                    else {
                        roles.remove(field);
                        safe.put("modelIncompatible", true);
                    }
                }
            }
            for (var member : execution.path("members")) {
                String model = member.path("deploymentId").asText();
                if (!model.isEmpty()) describeModel((ObjectNode) member, draft, model);
                for (String field : CreationExecution.MEMBER_BINDINGS)
                    if (member.has(field))
                        ((ObjectNode) member).set(field, resourceAliases(field, member.get(field)));
            }
            safe.set("execution", execution);
        }
        return safe;
    }
}
