package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.AgentIconsApi;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.util.*;

/**
 * Lossless workbench representation of the single configuration authority, not a second compiler.
 */
public final class LegacyDefinitions {
    final Resources resources;

    public LegacyDefinitions(Resources resources) {
        this.resources = resources;
    }

    /** Apply only at creation. A missing policy on a stored revision keeps its original permissions. */
    static void initializeSandbox(ObjectNode definition) {
        if (definition.has("sandbox")) return;
        var sandbox = definition.putObject("sandbox")
                .put("mode", "auto")
                .put("skills", true)
                .put("read", true)
                .put("write", true)
                .put("workspace", true);
        sandbox.putArray("languages").add("python").add("node").add("java").add("shell");
    }

    ObjectNode initial(JsonNode input) {
        fields(
                input,
                "name",
                "goal",
                "kind",
                "templateKey",
                "deploymentId",
                "knowledgeBindings",
                "a2uiEnabled",
                "a2uiCardIds",
                "systemPrompt",
                "runtime",
                "completionPolicy",
                "execution");
        String name = required(input, "name", 80),
                kind = input.path("kind").asText("single"),
                template =
                        input.path("templateKey")
                                .asText(kind.equals("single") ? "single" : "supervisor");
        var member =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("key", "main")
                        .put("name", name)
                        .put("role", kind.equals("single") ? "assistant" : "coordinator")
                        .put("systemPrompt", input.path("systemPrompt").asText(""));
        member.set(
                "deploymentId",
                input.hasNonNull("deploymentId") ? input.get("deploymentId") : NullNode.instance);
        member.putArray("skillVersionIds");
        member.putArray("mcpConnectionIds");
        if (input.has("knowledgeBindings")) member.set("knowledgeBindings", input.get("knowledgeBindings"));
        if (input.has("a2uiEnabled")) member.set("a2uiEnabled", input.get("a2uiEnabled"));
        if (input.has("a2uiCardIds")) member.set("a2uiCardIds", input.get("a2uiCardIds"));
        var definition =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("kind", kind)
                        .put("templateKey", template);
        definition.putArray("members").add(member);
        if (input.has("runtime")) definition.set("runtime", input.get("runtime"));
        if (input.has("completionPolicy")) definition.set("completionPolicy", input.get("completionPolicy"));
        if (input.has("execution"))
            CreationExecution.attach(definition, member, input.get("execution"),
                    resources != null && resources.sessionMode == io.agentstudio.platform.config.SessionMode.EXECUTION);
        return definition;
    }

    public JsonNode canonical(
            Accounts.Actor a, String name, String goal, JsonNode legacy, String versionId)
            throws Exception {
        fields(legacy, "kind", "templateKey", "icon", "members", "execution", "runtime", "sandbox", "completionPolicy");
        String kind = required(legacy, "kind", 10), template = required(legacy, "templateKey", 20);
        if (!Set.of("single", "multi").contains(kind)
                || !Set.of("single", "supervisor", "sequential", "parallel").contains(template)
                || kind.equals("single") != template.equals("single"))
            throw fail(400, "INVALID_TEAM_MODE");
        if (!legacy.path("members").isArray()
                || legacy.path("members").isEmpty()
                || legacy.path("members").size() > 16
                || kind.equals("single") && legacy.path("members").size() != 1)
            throw fail(400, "INVALID_MEMBERS");
        if (goal.length() > 500) throw fail(400, "INVALID_GOAL");
        AgentIconsApi.validate(resources, a, legacy.path("icon"));
        for (var member : legacy.path("members"))
            AgentIconsApi.validate(resources, a, member.path("icon"));
        var output =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("schemaVersion", "agent-definition/1")
                        .put("name", name);
        if (legacy.has("sandbox")) output.set("sandbox", legacy.get("sandbox"));
        if (legacy.has("runtime")) output.set("runtime", legacy.get("runtime"));
        var presentation =
                output.putObject("presentation")
                        .put("versionId", versionId)
                        .put("kind", kind)
                        .put("templateKey", template)
                        .put("goal", goal);
        if (legacy.has("icon")) presentation.set("icon", legacy.get("icon"));
        if (legacy.hasNonNull("completionPolicy")) output.set("completionPolicy", legacy.get("completionPolicy"));
        var options = presentation.putObject("members");
        var members = output.putArray("members");
        output.set("limits", node(Map.of("maxIterations", 8, "timeoutMs", 120000)));
        return resources.db.read(
                c -> {
                    Set<String> keys = new HashSet<>();
                    for (var member : legacy.path("members")) {
                        fields(
                                member,
                                "key",
                                "name",
                                "icon",
                                "role",
                                "systemPrompt",
                                "deploymentId",
                                "skillVersionIds",
                                "knowledgeBindings",
                                "mcpConnectionIds",
                                "customToolVersionIds",
                                "toolIds",
                                "memoryResourceIds",
                                "memoryWrite",
                                "a2uiEnabled",
                                "a2uiCardIds",
                                "parameterSettings",
                                "maxInputTokens",
                                "contextPolicy",
                                "allowTargets",
                                "executionPolicy");
                        String key = required(member, "key", 64);
                        if (!key.matches("[A-Za-z][A-Za-z0-9_-]*") || !keys.add(key))
                            throw fail(400, "INVALID_MEMBER_KEY");
                        String memberName = required(member, "name", 80),
                                role = required(member, "role", 80);
                        if (!member.path("systemPrompt").isTextual()
                                || member.path("systemPrompt").asText().length() > 32768)
                            throw fail(400, "INVALID_SYSTEM_PROMPT");
                        var m =
                                members.addObject()
                                        .put("key", key)
                                        .put("name", memberName)
                                        .put("systemPrompt", member.path("systemPrompt").asText());
                        var ui = options.putObject(key).put("role", role);
                        for (String field :
                                List.of(
                                        "icon",
                                        "parameterSettings",
                                        "contextPolicy",
                                        "executionPolicy",
                                        "memoryResourceIds",
                                        "memoryWrite",
                                        "a2uiEnabled",
                                        "a2uiCardIds",
                                        "toolIds"))
                            if (member.has(field)) ui.set(field, member.get(field));
                        if (member.has("a2uiEnabled") && !member.path("a2uiEnabled").isBoolean())
                            throw fail(400, "INVALID_A2UI_ENABLED");
                        if (member.has("a2uiCardIds")) {
                            var cardIds = member.path("a2uiCardIds");
                            if (!cardIds.isArray() || cardIds.size() > 12)
                                throw fail(400, "INVALID_A2UI_CARD_IDS");
                            for (var cid : cardIds) {
                                if (!cid.isTextual()) throw fail(400, "INVALID_A2UI_CARD_IDS");
                                RequestFields.uuid(cid.asText());
                            }
                        }
                        m.putNull("model");
                        m.putObject("parameters");
                        JsonNode config = MissingNode.getInstance();
                        if (member.hasNonNull("deploymentId")) {
                            String id = RequestFields.uuid(member.path("deploymentId").asText());
                            var model = resources.get(c, a, "deployment", id, null, false);
                            config = model.path("config");
                            m.set("model", pin(model));
                            var overrides = member.path("parameterSettings");
                            if (!overrides.isMissingNode())
                                resources.validate("parameter-settings", overrides);
                            if (overrides.has("system"))
                                throw fail(400, "MEMBER_SYSTEM_PROMPT_ONLY");
                            m.set("parameters", ModelParameters.forMember(model, overrides, members.size()));
                        }
                        if (member.has("maxInputTokens")) {
                            ModelParameters.validateInputLimit(member, config, members.size());
                            m.set("maxInputTokens", member.get("maxInputTokens"));
                        }
                        m.set(
                                "skills",
                                resourcePins(c, a, member.path("skillVersionIds"), "skill"));
                        if (member.has("knowledgeBindings"))
                            m.set("knowledgeBindings", member.get("knowledgeBindings"));
                        m.set(
                                "mcpBindings",
                                resourcePins(c, a, member.path("mcpConnectionIds"), "mcp"));
                        if (member.has("customToolVersionIds"))
                            m.set("customToolBindings", resourcePins(c, a, member.get("customToolVersionIds"), "tool"));
                        var targets = member.path("allowTargets");
                        if (!targets.isMissingNode() && !targets.isArray())
                            throw fail(400, "INVALID_DELEGATION_TARGET");
                        m.set(
                                "allowTargets",
                                targets.isArray()
                                        ? targets
                                        : ConfigurationStore.JSON.createArrayNode());
                        if (members.size() == 1) {
                            output.put("entryMemberKey", key);
                            if (member.has("executionPolicy")) {
                                var policy = member.get("executionPolicy");
                                fields(policy, "maxTurns", "timeoutSeconds");
                                int turns = policy.path("maxTurns").asInt(8),
                                        timeout = policy.path("timeoutSeconds").asInt(120);
                                if (turns < 1 || turns > 32 || timeout < 1 || timeout > 300)
                                    throw fail(400, "EXECUTION_LIMIT_UNSUPPORTED");
                                output.set(
                                        "limits",
                                        node(
                                                Map.of(
                                                        "maxIterations",
                                                        turns,
                                                        "timeoutMs",
                                                        timeout * 1000)));
                            }
                        }
                    }
                    if (kind.equals("single")) output.put("name", members.get(0).path("name").asText());
                    var firstUi = options.path(members.get(0).path("key").asText());
                    if (firstUi.has("icon") && (kind.equals("single") || !presentation.has("icon")))
                        presentation.set("icon", firstUi.get("icon"));
                    for (int i = 0; i < members.size(); i++)
                        if (!members.get(i).path("allowTargets").isEmpty()
                                && (!template.equals("supervisor") || i != 0))
                            throw fail(400, "INVALID_DELEGATION_OWNER");
                    if (legacy.has("execution")) CreationExecution.project(output, legacy);
                    return output;
                });
    }

    ArrayNode resourcePins(Connection c, Accounts.Actor a, JsonNode ids, String type)
            throws Exception {
        if (!ids.isArray() || ids.size() > 32) throw fail(400, "INVALID_RESOURCE_BINDINGS");
        var result = ConfigurationStore.JSON.createArrayNode();
        Set<String> seen = new HashSet<>();
        for (var id : ids) {
            String value = RequestFields.uuid(id.asText());
            if ("tool".equals(type) && !value.equals(id.textValue())) throw fail(400, "INVALID_RESOURCE_BINDINGS");
            if (!seen.add(value)) throw fail(400, "DUPLICATE_RESOURCE_BINDING");
            // Old pages submit immutable version UUIDs. Restrict the lookup before resolving the
            // version.
            var row =
                    one(
                            c,
                            "SELECT r.id,v.revision FROM studio_res_item_view r JOIN"
                                + " studio_res_version_view v ON v.resource_id=r.id WHERE v.id=?"
                                + " AND r.kind='agent-resource' AND r.tenant_id=? AND r.space_id=?"
                                + " AND r.owner_id=? AND r.deleted=FALSE",
                            value,
                            a.tenantId(),
                            a.spaceId(),
                            a.userId());
            // Business tools always require a published version, never a mutable resource id.
            if (row == null && "tool".equals(type)) throw fail(404, "TOOL_VERSION_NOT_FOUND");
            JsonNode resource =
                    row == null
                            ? resources.get(c, a, "agent-resource", value, null, false)
                            : resources.get(
                                    c,
                                    a,
                                    "agent-resource",
                                    text(row, "id"),
                                    number(row, "revision"),
                                    false);
            if (!resource.path("type").asText().equals(type))
                throw fail(400, "RESOURCE_TYPE_MISMATCH");
            result.add(pin(resource));
        }
        return result;
    }

    static ObjectNode pin(JsonNode resource) {
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("id", resource.path("id").asText())
                .put("revision", resource.path("revision").asText());
    }

    JsonNode workbench(Accounts.Actor a, JsonNode definition) throws Exception {
        var p = definition.path("presentation");
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put(
                                "kind",
                                p.path("kind")
                                        .asText(
                                                definition.path("members").size() == 1
                                                        ? "single"
                                                        : "multi"))
                        .put(
                                "templateKey",
                                p.path("templateKey")
                                        .asText(
                                                definition.path("members").size() == 1
                                                        ? "single"
                                                        : "supervisor"));
        if (definition.has("execution"))
            out.set("execution", CreationExecution.editablePolicy(definition.get("execution")));
        if (definition.has("completionPolicy")) out.set("completionPolicy", definition.get("completionPolicy"));
        if (definition.has("sandbox")) out.set("sandbox", definition.get("sandbox"));
        if (definition.has("runtime")) out.set("runtime", definition.get("runtime"));
        if (p.has("icon")) out.set("icon", p.get("icon"));
        var members = out.putArray("members");
        return resources.db.read(
                c -> {
                    for (var m : definition.path("members")) {
                        var member =
                                members.addObject()
                                        .put("key", m.path("key").asText())
                                        .put("name", m.path("name").asText())
                                        .put("role", "assistant")
                                        .put("systemPrompt", m.path("systemPrompt").asText());
                        var ui = p.path("members").path(m.path("key").asText());
                        if (ui.isObject()) member.setAll((ObjectNode) ui);
                        if (m.has("maxInputTokens")) member.set("maxInputTokens", m.get("maxInputTokens"));
                        member.set(
                                "deploymentId",
                                m.path("model").isObject()
                                        ? m.path("model").path("id")
                                        : NullNode.instance);
                        // A workbench draft stores explicit settings in its presentation.
                        // Compiled values may merely be inherited defaults of the previous model.
                        // Only native definitions without an editor record need this backfill.
                        if (!ui.isObject() && !m.path("parameters").isEmpty())
                            member.set("parameterSettings", ModelParameters.customSettings(m.path("parameters")));
                        if (m.has("knowledgeBindings")) member.set("knowledgeBindings", m.get("knowledgeBindings"));
                        for (String type : List.of("skills", "mcpBindings", "customToolBindings")) {
                            if ("customToolBindings".equals(type) && !m.has(type)) continue;
                            var ids = member.putArray(switch (type) {
                                case "skills" -> "skillVersionIds";
                                case "customToolBindings" -> "customToolVersionIds";
                                default -> "mcpConnectionIds";
                            });
                            for (var pin : m.path(type)) {
                                // Historical pins remain visible after a resource is removed; do
                                // not substitute the current resource.
                                var row =
                                        one(
                                                c,
                                                "SELECT v.id FROM studio_res_item_view r JOIN"
                                                        + " studio_res_version_view v ON"
                                                        + " v.resource_id=r.id WHERE r.id=? AND"
                                                        + " v.revision=? AND r.tenant_id=? AND"
                                                        + " r.space_id=? AND r.owner_id=?",
                                                pin.path("id").asText(),
                                                pin.path("revision").asLong(),
                                                a.tenantId(),
                                                a.spaceId(),
                                                a.userId());
                                if (row != null) ids.add(text(row, "id"));
                                else ids.add(pin.path("id").asText());
                            }
                        }
                        member.set("allowTargets", m.path("allowTargets"));
                    }
                    return out;
                });
    }
}
