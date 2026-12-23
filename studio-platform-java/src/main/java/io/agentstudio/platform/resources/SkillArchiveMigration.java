package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.minio.errors.ErrorResponseException;

import java.security.MessageDigest;
import java.sql.Connection;
import java.util.List;
import java.util.Map;

/** Offline conversion of Skill storage only. Never change a pinned resource snapshot. */
public final class SkillArchiveMigration {
    private SkillArchiveMigration() {}

    public record Report(long legacyVersions, long alreadyRaw, long uploaded, long indexedFiles) {}

    public static Report migrate(Jdbc db, SkillPackagesApi.Blobs blobs, boolean apply)
            throws Exception {
        if (blobs == null) throw fail(400, "SKILL_STORAGE_REQUIRED");
        long legacy = 0, raw = 0, uploads = 0, indexed = 0;
        String after = "";
        while (true) {
            String cursor = after;
            var batch =
                    db.read(
                            c ->
                                    rows(
                                            c,
                                            """
                                            SELECT r.tenant_id,r.space_id,r.owner_id,r.id,r.kind,v.id AS version_id,
                                                   v.content_hash,v.body_json
                                              FROM studio_res_version_view v
                                              JOIN studio_res_item_view r ON r.id=v.resource_id
                                             WHERE v.id>? AND r.deleted=FALSE AND
                                                   (r.kind='skill-workspace' OR (r.kind='agent-resource'
                                                    AND JSON_VALUE(v.body_json,'$.type')='skill'))
                                             ORDER BY v.id LIMIT 64
                                            """,
                                            cursor));
            if (batch.isEmpty()) break;
            for (var row : batch) {
                after = text(row, "version_id");
                var entry = entry(row);
                if (entry == null) continue; // Original instruction-only version, no file object.
                var source = entry.read(db, blobs);
                var files = entry.validate(source);
                var index = (ArrayNode) SkillWorkspaceFiles.index(files);
                var state = db.read(c -> entry.check(c, index, false));
                if (state.raw()) {
                    raw++;
                    continue;
                }
                legacy++;
                if (state.files().isEmpty()) indexed += files.size();
                String key = entry.archive.key(entry.owner, entry.hash);
                byte[] bytes = SkillArchives.packed(files);
                if (stage(blobs, key, bytes, apply)) uploads++;
                if (apply)
                    db.tx(
                            c -> {
                                entry.commit(c, index, state);
                                return null;
                            });
            }
        }
        return new Report(legacy, raw, uploads, indexed);
    }

    private static Entry entry(Map<String, Object> row) throws Exception {
        String body = text(row, "body_json");
        if (!Passwords.digest(body).equals(text(row, "content_hash")))
            throw fail(409, "SKILL_RESOURCE_HASH_MISMATCH");
        var fixed = (ObjectNode) ConfigurationStore.JSON.readTree(body);
        boolean draft = SkillWorkspaceApi.KIND.equals(text(row, "kind"));
        var metadata = draft ? fixed : fixed.path("manifest");
        if (!metadata.isObject() || draft == fixed.has("manifest"))
            throw fail(409, "SKILL_ARCHIVE_MISMATCH");
        String field = draft ? "archiveHash" : "workspaceArchiveHash";
        boolean script = !draft && metadata.has("packageHash");
        if (script && metadata.has(field)) throw fail(409, "SKILL_ARCHIVE_MISMATCH");
        if (!draft
                && !script
                && !metadata.has(field)
                && !metadata.has("storageFormat")
                && !metadata.has("files")
                && SkillScripts.readable(metadata)) return null;
        String hash = metadata.path(script ? "packageHash" : field).asText();
        if (!hash.matches("[a-f0-9]{64}")) throw fail(409, "SKILL_ARCHIVE_MISMATCH");
        fixed.put("id", text(row, "id"))
                .put("versionId", text(row, "version_id"))
                .put("contentHash", text(row, "content_hash"));
        var owner =
                new WorkspacePrincipal(
                        text(row, "tenant_id"), text(row, "space_id"), text(row, "owner_id"));
        return new Entry(
                owner, fixed, script ? SkillArchives.PACKAGE : SkillArchives.WORKSPACE, hash);
    }

    private record Entry(
            WorkspacePrincipal owner, ObjectNode fixed, SkillArchives archive, String hash) {
        private ArrayNode read(Jdbc db, SkillPackagesApi.Blobs blobs) throws Exception {
            var current = db.read(c -> archive.index(c, owner, fixed, hash, false));
            if (current.raw()) return archive.read(db, blobs, owner, fixed);
            byte[] data;
            try {
                data = blobs.get(archive.baseKey(owner, hash) + ".json");
            } catch (ConfigurationStore.Failure error) {
                throw error;
            } catch (Exception unavailable) {
                throw fail(503, "SKILL_ARCHIVE_UNAVAILABLE");
            }
            if (data == null || data.length > SkillWorkspaceFiles.MAX_WIRE)
                throw fail(409, "SKILL_ARCHIVE_MISMATCH");
            if (archive == SkillArchives.WORKSPACE && !SkillPackagesApi.digest(data).equals(hash))
                throw fail(409, "SKILL_ARCHIVE_MISMATCH");
            try {
                var legacy =
                        ConfigurationStore.JSON
                                .reader()
                                .with(
                                        com.fasterxml.jackson.core.JsonParser.Feature
                                                .STRICT_DUPLICATE_DETECTION)
                                .with(
                                        com.fasterxml.jackson.databind.DeserializationFeature
                                                .FAIL_ON_TRAILING_TOKENS)
                                .readTree(data);
                // Preserve the original script-package validator and its exact error codes.
                if (archive == SkillArchives.PACKAGE) {
                    if (!(legacy instanceof ArrayNode files))
                        throw fail(409, "SKILL_ARCHIVE_CORRUPT");
                    return files;
                }
                return SkillWorkspaceFiles.normalize(legacy);
            } catch (ConfigurationStore.Failure error) {
                throw error;
            } catch (Exception corrupt) {
                throw fail(409, "SKILL_ARCHIVE_CORRUPT");
            }
        }

        ArrayNode validate(ArrayNode source) throws Exception {
            if (archive == SkillArchives.PACKAGE) {
                var input = (ObjectNode) fixed.path("manifest").deepCopy();
                input.remove(List.of("executionMode", "scriptsDeclared", "storageFormat", "policyDigest", "workspaceContentDigest", "pythonTarget"));
                input.put("idempotencyKey", fixed.path("versionId").asText());
                input.set("files", source);
                SkillPackagesApi.validate(input);
            }
            var files = SkillWorkspaceFiles.normalize(source);
            if (!archive.hash(files).equals(hash)) throw fail(409, "SKILL_ARCHIVE_MISMATCH");
            return files;
        }

        SkillArchives.Index check(Connection c, ArrayNode expected, boolean lock) throws Exception {
            var current = archive.index(c, owner, fixed, hash, lock);
            if ((current.raw() || !current.files().isEmpty()) && !current.files().equals(expected))
                throw fail(409, "SKILL_FILE_INDEX_MISMATCH");
            return current;
        }

        void commit(Connection c, ArrayNode index, SkillArchives.Index previous) throws Exception {
            if (!check(c, index, true).equals(previous)) throw fail(409, "SKILL_ARCHIVE_CHANGED");
            String version = fixed.path("versionId").asText();
            if (previous.files().isEmpty()) {
                int ordinal = 0;
                for (JsonNode file : index) {
                    update(
                            c,
                            """
                            INSERT INTO studio_skill_file
                            (version_id,ordinal_no,file_path,content_digest,file_size,is_text)
                            VALUES (?,?,?,?,?,?)
                            """,
                            version,
                            ordinal++,
                            file.path("path").asText(),
                            file.path("sha256").asText(),
                            file.path("size").asInt(),
                            file.path("text").asBoolean());
                }
            }
            if (update(
                                    c,
                                    "UPDATE studio_skill_detail SET storage_format=? WHERE"
                                        + " version_id=? AND storage_format IS NULL",
                                    SkillArchives.RAW,
                                    version)
                            != 1
                    || !check(c, index, false).raw()) throw fail(409, "SKILL_ARCHIVE_CHANGED");
        }
    }

    /** A timeout or permission failure is not proof that the destination is absent. */
    private static boolean stage(
            SkillPackagesApi.Blobs blobs, String key, byte[] bytes, boolean apply)
            throws Exception {
        try {
            byte[] existing;
            try {
                existing = blobs.get(key);
            } catch (ErrorResponseException error) {
                if (!"NoSuchKey".equals(error.errorResponse().code())) throw error;
                existing = null;
            }
            boolean created = false;
            if (existing == null) {
                if (!apply) return false;
                created = blobs.putIfAbsent(key, bytes);
                existing = blobs.get(key);
            }
            if (!MessageDigest.isEqual(bytes, existing)) throw fail(409, "SKILL_ARCHIVE_MISMATCH");
            return created;
        } catch (ConfigurationStore.Failure failure) {
            throw failure;
        } catch (Exception unavailable) {
            throw fail(503, "SKILL_ARCHIVE_UNAVAILABLE");
        }
    }
}
