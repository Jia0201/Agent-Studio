package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.compilation.BuiltinDefinition;

/** Shared identity, version and capability registry for registration and the administrator directory. */
public enum BuiltinAgent implements BuiltinDefinition {
    AGENT("studio-internal-builder-v2", "1.2", BuilderSkillCatalog.HOME),
    SKILL("studio-internal-skill-builder-v1", "1.2", BuilderSkillCatalog.SKILL),
    CARD("studio-internal-a2ui-builder-v1", "1.1", BuilderSkillCatalog.CARD),
    SEED("studio-internal-eval-seed-v1", "1.0", "evaluation-seed", "种子问题生成助手", null),
    JUDGE("studio-internal-eval-judge-v1", "1.0", "evaluation", "评测助手", null);

    private static final java.util.List<String> HOME_DIRECTORIES =
            java.util.List.of("skills", "mcp", "prompts", "models", "cards", "knowledge");

    static boolean directoryTool(String name) {
        return name.startsWith("studio_list_") && HOME_DIRECTORIES.contains(name.substring("studio_list_".length()));
    }

    static final String NO_MEMORY_FILE = ".studio-builder-no-memory-v1";
    private final String runtimeId;
    private final String version;
    private final String id;
    private final String displayName;
    private final BuilderSkillCatalog catalog;

    BuiltinAgent(String runtimeId, String version, BuilderSkillCatalog catalog) {
        this(runtimeId, version, catalog.id(), catalog.displayName(), catalog);
    }

    BuiltinAgent(String runtimeId, String version, String id, String displayName, BuilderSkillCatalog catalog) {
        this.runtimeId = runtimeId;
        this.version = version;
        this.id = id;
        this.displayName = displayName;
        this.catalog = catalog;
    }

    public String runtimeId() { return runtimeId; }
    public String version() { return version; }
    public String id() { return id; }
    public String displayName() { return displayName; }
    public BuilderSkillCatalog catalog() { return catalog; }

    boolean readsSkills() { return catalog != null; }

    /** These three definitions consist only of server-owned prompt and catalogue files. */
    boolean inlineFiles() { return catalog != null; }

    public ObjectNode files() {
        var files = JSON.createObjectNode().put(NO_MEMORY_FILE, "1");
        if (this == AGENT) files.put(".studio-workspace-tools-v1", String.join(",", HOME_DIRECTORIES));
        if (catalog != null) catalog.definitionFiles().forEach(files::put);
        return files;
    }

    public ArrayNode pins() {
        return catalog == null ? JSON.createArrayNode() : catalog.runtimeSkills();
    }

    static BuiltinAgent resolve(String runtimeId) {
        for (var agent : values()) if (agent.runtimeId.equals(runtimeId)) return agent;
        throw fail(409, "BUILDER_DEFINITION_MISMATCH");
    }

    /** The scoped gateway freezes inline files together with the assistant registration. */
    ObjectNode registrationFiles(JsonNode definition) {
        if (!inlineFiles() || !matchesCompiled(definition) || !definition.path("system").isTextual()
                || definition.has("workspaceId") || definition.has("workspaceBinding"))
            throw fail(422, "BUILDER_DEFINITION_MISMATCH");
        return files().put("AGENTS.md", definition.get("system").textValue());
    }

    void verifyRegistration(JsonNode expected, JsonNode actual) {
        if (inlineFiles()) {
            if (actual.has("workspaceId") || actual.has("workspaceBinding")
                    || !registrationFiles(expected).equals(actual.path("definitionFiles")))
                throw fail(502, "BUILDER_DEFINITION_MISMATCH");
        } else if (actual.path("workspaceId").asText("").isBlank()
                || actual.at("/workspaceBinding/version").asInt() < 1
                || actual.at("/workspaceBinding/digest").asText("").isBlank()) {
            throw fail(502, "BUILDER_DEFINITION_MISMATCH");
        }
    }

    boolean matchesCompiled(JsonNode definition) {
        if (!displayName.equals(definition.path("name").textValue())
                || !files().equals(definition.path("definitionFiles"))
                || !pins().equals(definition.path("skills"))
                || !definition.path("model").asText().matches("studio:[a-f0-9]{64}")) return false;
        int readers = 0;
        for (var toolset : definition.path("tools")) {
            for (var tool : toolset.path("configs")) {
                if (!"load_skill_through_path".equals(tool.path("name").textValue())) continue;
                if (!tool.path("enabled").asBoolean()
                        || !"always_allow".equals(tool.at("/permissionPolicy/type").textValue())) return false;
                readers++;
            }
        }
        return readers == (readsSkills() ? 1 : 0);
    }
}
