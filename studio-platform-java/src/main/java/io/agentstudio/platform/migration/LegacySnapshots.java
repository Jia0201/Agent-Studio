package io.agentstudio.platform.migration;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.compilation.CompiledTeamDefinition;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.compilation.SnapshotStorage;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.Resources;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Offline import from a frozen directory. A missing pin, conflict or orphan aborts the transaction. */
public final class LegacySnapshots {
    private LegacySnapshots() {}

    public record Report(int definitions, int modelPins) {}

    private static String read(Path file, int limit) throws Exception {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > limit)
            throw fail(409, "INVALID_SNAPSHOT_FILE");
        try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = stream.readNBytes(limit + 1);
            if (bytes.length > limit) throw fail(413, "SNAPSHOT_TOO_LARGE");
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        }
    }

    private static String fingerprint(JsonNode member) {
        String model = member.path("model").asText();
        if (!model.matches("studio:[a-f0-9]{64}")) throw fail(409, "INVALID_MODEL_REFERENCE");
        return model.substring(7);
    }

    /** Preserve all member bindings even when several members share a fingerprint. */
    static Map<String, List<JsonNode>> pins(JsonNode definition, JsonNode saved) throws Exception {
        var bindings = new TreeMap<String, List<JsonNode>>();
        var expected = new HashMap<String, JsonNode>();
        for (var member : saved.path("members")) {
            String key = member.path("key").asText();
            if (key.isBlank() || !member.path("model").isObject()
                    || expected.putIfAbsent(key, member.path("model")) != null)
                throw fail(409, "SNAPSHOT_MEMBER_MISMATCH");
        }
        String entry = saved.path("entryMemberKey").asText();
        String root = fingerprint(definition);
        if (!expected.containsKey(entry)) throw fail(409, "SNAPSHOT_MEMBER_MISMATCH");
        var team = definition.path("definitionFiles").path(CompiledTeamDefinition.FILE);
        if (team.isTextual()) {
            var group = JSON.readTree(team.asText());
            CompiledTeamDefinition.validateCompiled(group);
            if (!entry.equals(group.path("entryMemberKey").asText()))
                throw fail(409, "SNAPSHOT_MEMBER_MISMATCH");
            for (var member : group.path("members")) {
                String key = member.path("key").asText();
                var reference = expected.remove(key);
                String pin = fingerprint(member.path("definition"));
                if (reference == null || entry.equals(key) && !root.equals(pin))
                    throw fail(409, "SNAPSHOT_MEMBER_MISMATCH");
                bindings.computeIfAbsent(pin, ignored -> new ArrayList<>()).add(reference);
            }
        } else {
            bindings.put(root, List.of(expected.remove(entry)));
        }
        if (!expected.isEmpty()) throw fail(409, "SNAPSHOT_MEMBER_MISMATCH");
        return bindings;
    }

    static void checkBinding(JsonNode reference, JsonNode pin) {
        var dependencies = reference.path("dependencies");
        if (!pin.has("source")) {
            if (dependencies.isObject()) throw fail(409, "SNAPSHOT_MODEL_MISMATCH");
            return;
        }
        var source = pin.path("source");
        sameVersion(reference, source, "deployment");
        if (dependencies.isObject()) {
            sameVersion(dependencies.path("provider"), source, "provider");
            sameVersion(dependencies.path("credential"), source, "credential");
        }
    }

    private static void sameVersion(JsonNode reference, JsonNode source, String kind) {
        String id = reference.path("id").asText();
        String revision = reference.path("revision").asText();
        if (id.isBlank() || !id.equals(source.path(kind + "Id").asText())
                || !revision.matches("[1-9][0-9]*")
                || !revision.equals(source.path(kind + "Revision").asText()))
            throw fail(409, "SNAPSHOT_MODEL_MISMATCH");
    }

    public static Report migrate(Resources resources, Path frozen, boolean apply) throws Exception {
        return migrate(resources, frozen, apply, null);
    }

    public static Report migrate(Resources resources, Path frozen, boolean apply, Path approvals) throws Exception {
        var report = scan(resources, frozen, apply, approvals, null);
        return new Report(report.definitions(), report.modelPins());
    }

    public record Classification(int configurations, int missingDefinitions, int definitions,
            int historicalKeys, int modelPins, int orphanDefinitions, int excludedPins,
            int unrecognizedFiles, Map<String, Integer> excludedDefinitions) {}

    /** Export only confirmed, complete sets. The frozen source is never changed or used at runtime. */
    public static Classification classify(Resources resources, Path frozen, Path destination,
            Path approvals) throws Exception {
        Path target = destination.toAbsolutePath().normalize();
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                || target.getParent().toRealPath().startsWith(frozen.toRealPath()))
            throw fail(409, "NEW_SNAPSHOT_DIRECTORY_REQUIRED");
        Path staged = Files.createTempDirectory(target.getParent(), ".snapshot-classification-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var report = scan(resources, frozen, false, approvals, staged);
        // Publish the staged directory only when every selected record has passed preflight.
        Files.move(staged, target);
        return report;
    }

    private static void export(Path directory, String name, String encoded) throws Exception {
        Path file = Files.createFile(directory.resolve(name),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, encoded, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private static Classification scan(Resources resources, Path frozen, boolean apply,
            Path approvals, Path output) throws Exception {
        // Legacy environment fixtures have no embedded owner. Require explicit, reviewed pairs;
        // never assign a shared environment pin to the first configuration encountered.
        var approved = new HashSet<String>();
        if (approvals != null) {
            for (String line : read(approvals, 4 * 1024 * 1024).lines().toList())
                if (!line.matches("[a-f0-9]{64}\t[a-f0-9]{64}") || !approved.add(line))
                    throw fail(409, "INVALID_LEGACY_MODEL_BINDING");
        }
        var checkedOwners = new HashMap<String, WorkspacePrincipal>();
        var resolver = new ExecutionResources(resources);
        if (!Files.isDirectory(frozen, LinkOption.NOFOLLOW_LINKS))
            throw fail(409, "FROZEN_IMPORT_REQUIRED");
        var definitions = new HashSet<String>();
        var models = new HashSet<String>();
        int unknown = 0;
        try (var files = Files.newDirectoryStream(frozen)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!name.endsWith(".json")) continue;
                if (name.matches("definition-[a-f0-9]{64}\\.json"))
                    definitions.add(name.substring(11, 75));
                else if (name.matches("[a-f0-9]{64}\\.json")) models.add(name.substring(0, 64));
                else if (output != null) unknown++;
                else throw fail(409, "UNRECOGNIZED_SNAPSHOT_FILE");
            }
        }
        int otherFiles = unknown;
        var snapshots = new CompiledSnapshots(resources.db, resources);
        return resources.db.tx(c -> {
            var matched = new HashSet<String>();
            var used = new HashSet<String>();
            var excluded = new TreeMap<String, Integer>();
            int configurations = 0, missing = 0, historical = 0, accepted = 0;
            long cursor = 0;
            while (true) {
                var configs = rows(c, "SELECT id,tenant_id,space_id,created_by,agent_id,revision,content_digest,definition_root_id AS definition_json"
                        + " FROM studio_agent_config WHERE id>? ORDER BY id LIMIT 256", cursor);
                for (var row : configs) {
                    cursor = number(row, "id");
                    var owner = new WorkspacePrincipal(text(row, "tenant_id"), text(row, "space_id"),
                            text(row, "created_by"));
                    var saved = JSON.createObjectNode().put("id", text(row, "agent_id"))
                            .put("revision", number(row, "revision"))
                            .put("contentSha256", text(row, "content_digest"));
                    String original = text(row, "definition_json");
                    if (!ConfigurationStore.hash(original).equals(saved.path("contentSha256").asText()))
                        throw fail(409, "CONFIGURATION_DIGEST_MISMATCH");
                    saved.set("definition", JSON.readTree(original));
                    configurations++;
                    String current = DefinitionCompiler.compilationKey(owner, saved);
                    // Early compilers always used the team key. Preserve it as a distinct
                    // historical definition, never substitute it for a strategy compilation.
                    String team = DefinitionCompiler.compilationKey(owner, saved, false);
                    if (!definitions.contains(current) && !definitions.contains(team)) missing++;
                    for (String key : current.equals(team) ? List.of(current) : List.of(current, team)) {
                        if (!definitions.contains(key)) continue;
                        if (!matched.add(key)) throw fail(409, "AMBIGUOUS_SNAPSHOT_OWNER");
                        if (!current.equals(key)) historical++;
                        try {
                            String raw = read(frozen.resolve("definition-" + key + ".json"), 24 * 1024 * 1024);
                            var definition = SnapshotStorage.decodeFrozen(raw, resources, key);
                            var pending = new TreeMap<String, String>();
                            var bindings = new HashSet<String>();
                            for (var binding : pins(definition, saved.path("definition")).entrySet()) {
                                String id = binding.getKey();
                                if (!models.contains(id)) throw fail(409, "MISSING_MODEL_PIN");
                                String encoded = read(frozen.resolve(id + ".json"), CompiledSnapshots.MAX_PIN_BYTES);
                                var model = CompiledSnapshots.checkedPin(id, encoded);
                                for (var reference : binding.getValue()) checkBinding(reference, model);
                                var source = model.path(model.has("source") ? "source" : "owner");
                                if (CompiledSnapshots.legacyEnvironment(model)) {
                                    if (!approved.remove(id + "\t" + key))
                                        throw fail(409, "UNPROVEN_MODEL_PIN_OWNER");
                                    bindings.add(id);
                                } else if (!owner.tenantId().equals(source.path("tenantId").asText())
                                        || !owner.workspaceId().equals(source.path("workspaceId").asText())
                                        || !owner.userId().equals(source.path("userId").asText()))
                                    throw fail(409, "UNPROVEN_MODEL_PIN_OWNER");
                                if (!owner.equals(checkedOwners.computeIfAbsent(id, unused -> owner)))
                                    throw fail(409, "AMBIGUOUS_MODEL_PIN_OWNER");
                                if (model.has("source")) resolver.verifyFrozenPin(c, owner, model);
                                resources.modelEndpoint(model.path("baseUrl").asText());
                                pending.put(id, encoded);
                            }
                            snapshots.process(c, owner, saved, key, JSON.writeValueAsString(definition),
                                    pending, bindings, apply);
                            if (output != null) export(output, "definition-" + key + ".json", raw);
                            for (var pin : pending.entrySet())
                                if (used.add(pin.getKey()) && output != null)
                                    export(output, pin.getKey() + ".json", pin.getValue());
                            accepted++;
                        } catch (ConfigurationStore.Failure error) {
                            if (output == null || error.status >= 500
                                    || "AMBIGUOUS_MODEL_PIN_OWNER".equals(error.getMessage())) throw error;
                            String reason = switch (error.getMessage()) {
                                case "UNPROVEN_MODEL_PIN_OWNER", "MISSING_MODEL_PIN", "MODEL_PIN_CORRUPT",
                                        "MODEL_PIN_INVALID", "MODEL_PIN_CONFLICT", "EXECUTION_RESOURCE_PIN_CONFLICT",
                                        "RESOURCE_VERSION_NOT_AUTHORIZED", "MODEL_ENDPOINT_NOT_ALLOWED",
                                        "INVALID_MODEL_REFERENCE", "RESOURCE_NOT_FOUND", "SNAPSHOT_MEMBER_MISMATCH",
                                        "SNAPSHOT_MODEL_MISMATCH", "MODEL_PIN_SCOPE_MISMATCH" -> error.getMessage();
                                default -> "UNVERIFIED_SNAPSHOT";
                            };
                            excluded.merge(reason, 1, Integer::sum);
                        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
                            if (output == null) throw error;
                            excluded.merge("INVALID_SNAPSHOT_JSON", 1, Integer::sum);
                        }
                    }
                }
                if (configs.size() < 256) break;
            }
            if (!approved.isEmpty()) throw fail(409, "UNUSED_LEGACY_MODEL_BINDING");
            if (output == null && (!matched.equals(definitions) || !used.equals(models)))
                throw fail(409, "UNASSIGNED_SNAPSHOT_FILES");
            return new Classification(configurations, missing, accepted, historical, used.size(),
                    definitions.size() - matched.size(), models.size() - used.size(), otherFiles, excluded);
        });
    }
}
