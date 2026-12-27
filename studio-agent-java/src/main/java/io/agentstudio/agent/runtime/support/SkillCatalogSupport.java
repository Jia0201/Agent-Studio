package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;

import java.util.List;
import java.util.Map;

/**
 * Read-only, in-memory Skill loader matching AgentScope's load_skill_through_path
 * semantics without any host filesystem access.
 */
public final class SkillCatalogSupport {
    public static final String LOAD_SKILL_TOOL_NAME = "load_skill_through_path";
    private static final ObjectMapper JSON = new ObjectMapper();

    private SkillCatalogSupport() {}

    /** A valid optional reference was missing from a published package with a readable entry point. */
    public static final class MissingAttachment extends IllegalArgumentException {
        private MissingAttachment() {
            super("SKILL_FILE_NOT_FOUND: Use SKILL.md and only the files it lists. Do not guess file names.");
        }
    }

    public static boolean hasSkills(RuntimeAgentSpec spec) {
        return spec != null && !spec.skills().isEmpty();
    }

    public static OpenAiCompatibleClient.ToolDefinition toolDefinition(RuntimeAgentSpec spec) {
        ObjectNode schema = JSON.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("skill_name")
                .put("type", "string")
                .put("description", "Published skill name to load.");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Relative file path inside the skill (defaults to SKILL.md).");
        schema.putArray("required").add("skill_name");

        StringBuilder desc = new StringBuilder(
                "Read SKILL.md first (omit path), then load only needed files by relative path. "
                        + "Reading does not execute anything. Use a separately authorized sandbox tool "
                        + "only when the task requires a script. Available Skills: ");
        for (int i = 0; i < spec.skills().size(); i++) {
            if (i > 0) {
                desc.append(", ");
            }
            String name = spec.skills().get(i).name();
            desc.append(name);
            String prefix = "skills/" + name + "/";
            if (spec.definitionFiles().containsKey(prefix + "SKILL.md")
                    && spec.definitionFiles().keySet().stream().noneMatch(
                            key -> key.startsWith(prefix) && !key.equals(prefix + "SKILL.md")))
                desc.append(" (SKILL.md only)");
        }
        return new OpenAiCompatibleClient.ToolDefinition(
                LOAD_SKILL_TOOL_NAME, desc.toString(), schema);
    }

    public static Map<String, Object> pathParameters() {
        return Map.of("type", "object", "additionalProperties", false, "required", List.of("path", "input"),
                "properties", Map.of(
                        "path", Map.of("type", "string", "minLength", 1, "maxLength", 240,
                                "description", "Exact relative path from this Skill's SKILL.md file list."),
                        "input", Map.of("type", "object", "description", "JSON input for the chosen script.")));
    }

    /** Syntax only. The platform must still authorize the file in the pinned package. */
    public static boolean validSelectionPath(String path) {
        if (path == null || path.isBlank() || path.length() > 240 || !path.equals(path.strip())
                || path.contains("\\") || path.contains(":") || path.chars().anyMatch(c -> c < 32 || c == 127))
            return false;
        for (String part : path.split("/", -1))
            if (part.isEmpty() || part.startsWith(".")) return false;
        return true;
    }

    public static String loadSkill(RuntimeAgentSpec spec, JsonNode arguments) {
        String skillName = arguments == null ? "" : arguments.path("skill_name").asText("");
        if (skillName.isBlank() && arguments != null) {
            skillName = arguments.path("skill_id").asText("");
        }
        String relativePath =
                arguments == null ? "SKILL.md" : arguments.path("path").asText("SKILL.md");
        if (relativePath.isBlank()) {
            relativePath = "SKILL.md";
        }
        if (skillName.isBlank()
                || skillName.contains("..")
                || skillName.contains("/")
                || relativePath.contains("..")
                || relativePath.startsWith("/")) {
            throw new IllegalArgumentException("Invalid skill path");
        }
        String key = "skills/" + skillName + "/" + relativePath;
        Map<String, String> files = spec.definitionFiles();
        if (!files.containsKey(key)) {
            if (arguments != null && arguments.path("path").isTextual() && validSelectionPath(relativePath)
                    && files.containsKey("skills/" + skillName + "/SKILL.md"))
                throw new MissingAttachment();
            throw new IllegalArgumentException("Invalid published skill file");
        }
        return files.get(key);
    }
}
