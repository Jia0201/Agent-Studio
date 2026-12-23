package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.Base64;

/** Resolves only a fixed, owner-authorized Skill archive. No filesystem or script execution. */
public final class SkillRuntimeFiles {
    public static final int MAX_DEFINITION_BYTES = 8 * 1024 * 1024;

    public static long putFile(ObjectNode files, String path, String content, long used)
            throws Exception {
        long next =
                used
                        + ConfigurationStore.JSON.writeValueAsBytes(java.util.Map.of(path, content))
                                .length
                        - 2
                        + (files.isEmpty() ? 0 : 1);
        if (next > MAX_DEFINITION_BYTES) throw fail(413, "SKILL_DEFINITION_BUDGET_EXCEEDED");
        files.put(path, content);
        return next;
    }

    public static void definitionBudget(JsonNode definition) throws Exception {
        if (ConfigurationStore.JSON.writeValueAsBytes(definition.path("definitionFiles")).length
                > MAX_DEFINITION_BYTES) throw fail(413, "SKILL_DEFINITION_BUDGET_EXCEEDED");
    }

    /**
     * CP publication excludes these paths; reject before publishing rather than silently lose
     * files.
     */
    public static void path(String path) {
        SkillPackagesApi.path(path);
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (path.contains("..") || lower.endsWith(".log.jsonl"))
            throw fail(422, "SKILL_OFFICIAL_PATH_RESERVED");
        var reserved =
                java.util.Set.of(
                        "sessions", "memory", "logs", "artifacts", "inputs", "outputs", ".git");
        for (String segment : lower.split("/"))
            if (reserved.contains(segment)) throw fail(422, "SKILL_OFFICIAL_PATH_RESERVED");
    }

    private final Resources resources;
    private final SkillPackagesApi.Blobs blobs;

    public SkillRuntimeFiles(Resources resources, SkillPackagesApi.Blobs blobs) {
        this.resources = resources;
        this.blobs = blobs;
    }

    public ObjectNode resolve(WorkspacePrincipal principal, JsonNode supplied) throws Exception {
        var pin =
                node(
                        java.util.Map.of(
                                "id",
                                supplied.path("id").asText(),
                                "revision",
                                supplied.path("revision").asText()));
        var fixed = new ExecutionResources(resources).resource(principal, "agent-resource", pin);
        var payload = (ObjectNode) fixed.deepCopy();
        Resources.strip(payload);
        if (!Passwords.digest(json(payload)).equals(fixed.path("contentHash").asText()))
            throw fail(409, "SKILL_RESOURCE_HASH_MISMATCH");
        var manifest = fixed.path("manifest");
        if (!manifest.equals(supplied.path("manifest")))
            throw fail(409, "SKILL_RESOURCE_SNAPSHOT_MISMATCH");
        if (!fixed.path("type").asText().equals("skill")
                || !SkillScripts.readable(manifest))
            throw fail(422, "SKILL_EXECUTION_MODE_NOT_AUTHORIZED");
        var result = ConfigurationStore.JSON.createObjectNode();
        if (!manifest.has("workspaceArchiveHash"))
            return result; // Original instruction-only records.
        var files = SkillArchives.WORKSPACE.read(resources.db, blobs, principal, fixed);
        if (!SkillWorkspaceFiles.index(files).equals(manifest.path("files")))
            throw fail(409, "SKILL_FILE_INDEX_MISMATCH");
        boolean instructions = false;
        for (var file : files) {
            String path = file.path("path").asText();
            path(path);
            byte[] bytes = SkillWorkspaceFiles.bytes(file);
            if (path.equals("SKILL.md")) {
                if (!SkillWorkspaceFiles.text(bytes).equals(manifest.path("instructions").asText()))
                    throw fail(409, "SKILL_INSTRUCTIONS_MISMATCH");
                instructions = true;
                continue; // Compiler generates the official front matter.
            }
            // The model sees a file inventory. Executable bytes stay in the verified archive.
            if (path.endsWith(".py")) continue;
            String content;
            try {
                content = SkillWorkspaceFiles.text(bytes);
            } catch (ConfigurationStore.Failure binary) {
                if (!binary.getMessage().equals("SKILL_TEXT_ENCODING_INVALID")) throw binary;
                content = "base64:" + Base64.getEncoder().encodeToString(bytes);
            }
            result.put(path, content);
        }
        if (!instructions) throw fail(409, "SKILL_INSTRUCTIONS_MISMATCH");
        return result;
    }
}
