package io.agentstudio.platform.compilation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.resources.Resources;

import java.util.List;

/** Preserve protocol documents on the wire. Store their structured fields and seal capability headers. */
public final class SnapshotStorage {
    private static final String SEALED = "_studioSealedHeaders";
    private static final List<String> DOCUMENTS =
            List.of(CompiledTeamDefinition.FILE, CompiledTeamDefinition.MODEL_ROLES, CompiledTeamDefinition.COMPLETION,
                    "studio/fixed-memory.json",
                    "studio/harnessCompaction.json", "studio/adkCompaction.json", "studio/piCompaction.json");

    private SnapshotStorage() {}

    public static boolean needsUpgrade(JsonNode definition) {
        for (var server : definition.path("mcpServers"))
            if (server.has("headers")) return true;
        var files = definition.path("definitionFiles");
        for (String name : DOCUMENTS)
            if (files.path(name).isTextual()) return true;
        for (var child : files.path(CompiledTeamDefinition.FILE).path("members"))
            if (needsUpgrade(child.path("definition"))) return true;
        return false;
    }

    public static String encode(JsonNode definition, Resources resources, String key) throws Exception {
        ObjectNode stored = definition.deepCopy();
        transform(stored, resources, key, false, 0);
        return JSON.writeValueAsString(stored);
    }

    public static JsonNode decode(String encoded, Resources resources, String key) throws Exception {
        var root = parse(encoded);
        if (needsUpgrade(root)) throw fail(409, "SNAPSHOT_MIGRATION_REQUIRED");
        transform(root, resources, key, true, 0);
        return root;
    }

    private static ObjectNode parse(String encoded) throws Exception {
        if (!(JSON.readTree(encoded) instanceof ObjectNode root))
            throw fail(409, "INVALID_COMPILED_DEFINITION");
        return root;
    }

    /** For the offline importer only. Runtime reads require sealed, structured storage. */
    public static JsonNode decodeFrozen(String encoded, Resources resources, String key) throws Exception {
        var root = parse(encoded);
        transform(root, resources, key, true, 0);
        return root;
    }

    private static void transform(ObjectNode root, Resources resources, String key, boolean read,
            int depth) throws Exception {
        if (depth > 1) throw fail(409, "INVALID_COMPILED_TEAM");
        int index = 0;
        for (var node : root.path("mcpServers")) {
            if (!(node instanceof ObjectNode server)) throw fail(409, "INVALID_MCP_BINDING");
            String aad = "compiled-mcp/" + key + "/" + index++ + "/"
                    + server.path("name").asText() + "/" + server.path("url").asText();
            if (read && server.has(SEALED)) {
                if (server.has("headers") || resources == null) throw fail(409, "INVALID_MCP_BINDING");
                String headers = resources.decrypt(server.path(SEALED).asText(), aad);
                server.remove(SEALED);
                server.set("headers", JSON.readTree(headers));
            } else if (!read) {
                if (server.has(SEALED)) throw fail(409, "INVALID_MCP_BINDING");
                if (server.has("headers")) {
                    if (resources == null) throw fail(409, "MCP_ENCRYPTION_REQUIRED");
                    String headers = JSON.writeValueAsString(server.remove("headers"));
                    server.put(SEALED, resources.encrypt(headers, aad));
                }
            }
        }
        if (!(root.path("definitionFiles") instanceof ObjectNode files)) return;
        for (String name : DOCUMENTS) {
            if (!files.has(name)) continue;
            var raw = files.get(name);
            boolean wire = raw.isTextual();
            if (!read && !wire) throw fail(409, "INVALID_COMPILED_DOCUMENT");
            JsonNode document = wire ? JSON.readTree(raw.asText()) : raw;
            if (!document.isObject()) throw fail(409, "INVALID_COMPILED_DOCUMENT");
            if (name.equals(CompiledTeamDefinition.FILE)) {
                int member = 0;
                for (var item : document.path("members")) {
                    if (!(item.path("definition") instanceof ObjectNode child))
                        throw fail(409, "INVALID_COMPILED_TEAM");
                    transform(child, resources, key + "/member/" + member++, read, depth + 1);
                }
            }
            if (read) {
                if (!wire) files.put(name, JSON.writeValueAsString(document));
            } else {
                files.set(name, document);
            }
        }
    }
}
