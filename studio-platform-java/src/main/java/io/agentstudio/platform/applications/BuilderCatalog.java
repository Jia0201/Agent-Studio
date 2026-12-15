package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.resources.AgentModelEndpoint;
import io.agentstudio.platform.resources.Resources;

import java.util.*;

/** Short references are local to one prompt. Never expose manifests, endpoints or credentials. */
final class BuilderCatalog {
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
    private final Map<String, String> ids = new HashMap<>();
    private final Map<String, String> aliases = new HashMap<>();

    static BuilderCatalog load(Resources resources, Accounts.Actor actor) throws Exception {
        return new BuilderCatalog(
                resources.privateLists(
                        WorkspaceScope.member(actor),
                        "provider",
                        "credential",
                        "deployment",
                        "agent-resource"));
    }

    static BuilderCatalog modelsOnly(Resources resources, Accounts.Actor actor) throws Exception {
        return new BuilderCatalog(
                resources.privateLists(
                        WorkspaceScope.member(actor), "provider", "credential", "deployment"));
    }

    String availableModel(String id) {
        return id != null && aliases.containsKey("model" + id) ? id : null;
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
                models.addObject().put("id", id).put("name", name).put("model", model);
                add("model", id, name + " (" + model + ")");
                break;
            }
        }
        for (var r : items.getOrDefault("agent-resource", List.of())) {
            String type = r.path("type").asText();
            if (!Set.of("skill", "mcp", "memory").contains(type)) continue;
            add(
                    type,
                    r.path(type.equals("memory") ? "id" : "versionId").asText(),
                    r.path("name").asText());
        }
    }

    private void add(String type, String id, String name) {
        String alias = type + (ids.size() + 1);
        ids.put(alias, id);
        aliases.put(type + id, alias);
        references.put(alias, name);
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

    ObjectNode describe(JsonNode draft) {
        var safe =
                JSON.createObjectNode()
                        .put("name", draft.path("name").asText())
                        .put("systemPrompt", draft.path("systemPrompt").asText());
        if (draft.hasNonNull("deploymentId"))
            safe.put("deploymentId", alias("model", draft.path("deploymentId").asText()));
        for (var field : TYPES.keySet()) {
            if (field.equals("deploymentId")) continue;
            var array = safe.putArray(field);
            for (var id : draft.path(field)) array.add(alias(TYPES.get(field), id.asText()));
        }
        if (draft.has("execution")) {
            var execution = CreationExecution.complete(draft.get("execution"));
            // Resource aliases are supplied above. Never forward opaque binding/model IDs.
            execution.remove("resources");
            for (var member : execution.path("members")) {
                String model = member.path("deploymentId").asText();
                if (!model.isEmpty())
                    ((ObjectNode) member).put("deploymentId", alias("model", model));
            }
            safe.set("execution", execution);
        }
        return safe;
    }
}
