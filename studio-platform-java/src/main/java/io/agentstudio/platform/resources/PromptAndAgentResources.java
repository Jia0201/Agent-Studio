package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Manages shared prompt templates and inline agent resources (skill/mcp/memory). */
final class PromptAndAgentResources {
    static final List<String> SKILL_LABELS =
            List.of("skillType", "executionMode", "scriptsDeclared", "legacyDigestLabel");

    private final Resources resources;

    PromptAndAgentResources(Resources resources) {
        this.resources = resources;
    }

    JsonNode prompt(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    ObjectNode b;
                    Long expected = null;
                    if (id == null) b = (ObjectNode) input.deepCopy();
                    else {
                        if (!input.path("expectedVersion").canConvertToLong()
                                || input.path("expectedVersion").asLong() < 1)
                            throw fail(400, "EXPECTED_VERSION_REQUIRED");
                        expected = input.path("expectedVersion").asLong();
                        b = (ObjectNode) resources.get(c, a, "prompt", id, null, true);
                        Resources.strip(b);
                        var changes = (ObjectNode) input.deepCopy();
                        changes.remove("expectedVersion");
                        b.setAll(changes);
                    }
                    resources.validate("prompt", b);
                    if (b.path("content").asText().getBytes(StandardCharsets.UTF_8).length > 51200)
                        throw fail(400, "PROMPT_TOO_LARGE");
                    if (!b.has("description")) b.put("description", "");
                    // Plain text is the default. Keep definitions already used by older clients
                    // without interpreting every pair of braces in a new document as a variable.
                    boolean inferVariables = input.has("supportedOperations") || input.hasNonNull("variables") && !input.path("variables").isEmpty();
                    var variables = ConfigurationStore.JSON.createArrayNode();
                    var names = new LinkedHashSet<String>();
                    var matcher =
                            java.util.regex.Pattern.compile("\\{\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}\\}")
                                    .matcher(b.path("content").asText());
                    while (matcher.find()) names.add(matcher.group(1));
                    if (inferVariables && names.size() > 100) throw fail(400, "PROMPT_VARIABLE_LIMIT");
                    Set<String> supplied = new HashSet<>();
                    for (var v : b.path("variables"))
                        if (!supplied.add(v.path("name").asText()))
                            throw fail(400, "DUPLICATE_PROMPT_VARIABLE");
                    for (String name : names) {
                        JsonNode match = null;
                        for (var v : b.path("variables"))
                            if (v.path("name").asText().equals(name)) match = v;
                        if (match == null && !inferVariables) continue;
                        if (match == null)
                            match =
                                    ConfigurationStore.JSON
                                            .createObjectNode()
                                            .put("name", name)
                                            .put("displayName", name)
                                            .put("description", "")
                                            .put("required", true)
                                            .put("defaultValue", "");
                        variables.add(match);
                    }
                    b.set("variables", variables);
                    return Resources.publicView("prompt", resources.save(c, a, "prompt", id, b, expected));
                });
    }

    static boolean legacySkillFlagsAllowed(JsonNode value) {
        return (!value.has("executionMode")
                        || "instruction_only".equals(value.path("executionMode").textValue()))
                && (!value.has("scriptsDeclared")
                        || (value.path("scriptsDeclared").isBoolean()
                                && !value.path("scriptsDeclared").booleanValue()));
    }

    static ObjectNode inlineSkillManifest(JsonNode m) {
        fields(m, "name", "description", "instructions", "executionMode", "scriptsDeclared");
        if (!required(m, "name", 80).matches("[a-zA-Z][a-zA-Z0-9_-]{0,79}")
                || !legacySkillFlagsAllowed(m)) throw fail(400, "INVALID_SKILL");
        if (m.has("description")
                && (!m.path("description").isTextual() || m.path("description").asText().length() > 500))
            throw fail(400, "INVALID_SKILL_DESCRIPTION");
        if (!m.path("instructions").isTextual()
                || m.path("instructions").asText().isBlank()
                || m.path("instructions").asText().length() > 50000)
            throw fail(400, "INVALID_SKILL_INSTRUCTIONS");
        ObjectNode manifest = m.deepCopy();
        manifest.remove(SKILL_LABELS);
        return manifest;
    }

    JsonNode agentResource(Accounts.Actor a, JsonNode body) throws Exception {
        fields(body, "type", "name", "manifest");
        String type = required(body, "type", 16);
        required(body, "name", 120);
        var m = body.path("manifest");
        if (!m.isObject()) throw fail(400, "INVALID_MANIFEST");
        ObjectNode b = body.deepCopy();
        if (type.equals("skill")) {
            b.set("manifest", inlineSkillManifest(m));
        } else if (type.equals("mcp")) {
            fields(m, "url", "transport", "readOnly", "allowedTools");
            resources.endpoint(required(m, "url", 500));
            if (!m.path("transport").asText().equals("streamable-http")
                    || !m.path("readOnly").asBoolean()
                    || !m.path("allowedTools").isArray()
                    || m.path("allowedTools").isEmpty()
                    || m.path("allowedTools").size() > 32) throw fail(400, "INVALID_MCP");
            Set<String> tools = new HashSet<>();
            for (var tool : m.path("allowedTools"))
                if (!tool.isTextual()
                        || !tool.asText().matches("[a-zA-Z_][a-zA-Z0-9_.-]{0,79}")
                        || !tools.add(tool.asText())) throw fail(400, "INVALID_MCP_TOOL");
        } else if (!type.equals("memory")) throw fail(400, "INVALID_RESOURCE_TYPE");
        return resources.db.tx(
                c -> {
                    if (type.equals("memory")) {
                        fields(m, "applicationId", "memberKey", "text");
                        required(m, "memberKey", 80);
                        if (!m.path("text").isTextual() || m.path("text").asText().length() > 50000)
                            throw fail(400, "INVALID_MEMORY");
                        if (one(
                                        c,
                                        "SELECT agent_id FROM studio_agent_app_view WHERE agent_id=? AND"
                                            + " tenant_id=? AND workspace_id=? AND created_by=?",
                                        required(m, "applicationId", 64),
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId())
                                == null) throw fail(404, "AGENT_NOT_FOUND");
                    }
                    b.put("readOnly", type.equals("mcp"));
                    if (!type.equals("skill")) b.put("scriptsDeclared", false);
                    return Resources.publicView(
                            "agent-resource", resources.save(c, a, "agent-resource", null, b, null));
                });
    }
}
