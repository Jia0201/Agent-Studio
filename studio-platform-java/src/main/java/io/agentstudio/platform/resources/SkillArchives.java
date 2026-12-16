package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.Arrays;

/**
 * A binary object contains only the original bytes in file-index order. One upload and one readback
 * suffice for up to 128 files. The immutable database revision owns paths, sizes and digests.
 */
enum SkillArchives {
    WORKSPACE("skill-workspaces"),
    PACKAGE("skills");

    static final String RAW = "raw-v1";
    private final String prefix;

    SkillArchives(String prefix) {
        this.prefix = prefix;
    }

    String baseKey(WorkspacePrincipal owner, String hash) {
        if (!hash.matches("[a-f0-9]{64}")) throw fail(409, "SKILL_ARCHIVE_MISMATCH");
        return prefix
                + "/"
                + owner.tenantId()
                + "/"
                + owner.workspaceId()
                + "/"
                + owner.userId()
                + "/"
                + hash;
    }

    String key(WorkspacePrincipal owner, String hash) {
        return baseKey(owner, hash) + ".bin";
    }

    String hash(JsonNode normalized) throws Exception {
        // Keep legacy digest semantics stable across the storage transition.
        return this == PACKAGE
                ? SkillPackagesApi.packageHash(normalized)
                : SkillPackagesApi.digest(ConfigurationStore.JSON.writeValueAsBytes(normalized));
    }

    /** Input is already validated, normalized and sorted by SkillWorkspaceFiles. */
    String write(
            SkillPackagesApi.Blobs blobs, WorkspacePrincipal owner, ArrayNode files)
            throws Exception {
        if (blobs == null) throw fail(503, "SKILL_STORAGE_NOT_CONFIGURED");
        String hash = hash(files);
        byte[] data = packed(files);
        String key = key(owner, hash);
        // Never retain a JDBC connection during remote I/O, or replay an unknown write.
        try {
            blobs.put(key, data);
            if (!MessageDigest.isEqual(data, blobs.get(key)))
                throw fail(409, "SKILL_ARCHIVE_MISMATCH");
        } catch (ConfigurationStore.Failure error) {
            throw error;
        } catch (Exception unavailable) {
            throw fail(503, "SKILL_ARCHIVE_UNAVAILABLE");
        }
        return hash;
    }

    static byte[] packed(ArrayNode files) {
        var out = new ByteArrayOutputStream();
        for (var file : files) {
            byte[] bytes = SkillWorkspaceFiles.bytes(file);
            if (out.size() + bytes.length > SkillWorkspaceFiles.MAX_TOTAL)
                throw fail(413, "SKILL_PACKAGE_TOO_LARGE");
            out.writeBytes(bytes);
        }
        return out.toByteArray();
    }

    /** The original package contract has no per-file size field. */
    ArrayNode portable(ArrayNode files) {
        if (this != PACKAGE) return files;
        var result = files.deepCopy();
        for (var file : result) ((ObjectNode) file).remove("size");
        return result;
    }

    ArrayNode read(Jdbc db, SkillPackagesApi.Blobs blobs, WorkspacePrincipal owner, JsonNode fixed)
            throws Exception {
        JsonNode metadata = fixed.has("manifest") ? fixed.path("manifest") : fixed;
        String hash =
                metadata.path(
                                this == PACKAGE
                                        ? "packageHash"
                                        : fixed.has("manifest")
                                                ? "workspaceArchiveHash"
                                                : "archiveHash")
                        .asText();
        if (blobs == null) throw fail(503, "SKILL_STORAGE_NOT_CONFIGURED");
        Index current = db.read(c -> index(c, owner, fixed, hash, false));
        if (!current.raw()) throw fail(409, "SKILL_ARCHIVE_MIGRATION_REQUIRED");
        String object = key(owner, hash);
        byte[] data;
        try {
            data = blobs.get(object);
        } catch (ConfigurationStore.Failure error) {
            throw error;
        } catch (Exception unavailable) {
            throw fail(503, "SKILL_ARCHIVE_UNAVAILABLE");
        }
        if (data == null || data.length > SkillWorkspaceFiles.MAX_TOTAL)
            throw fail(409, "SKILL_ARCHIVE_MISMATCH");
        var files = ConfigurationStore.JSON.createArrayNode();
        int offset = 0;
        for (var entry : current.files()) {
            int length = entry.path("size").asInt();
            if (length > data.length - offset) throw fail(409, "SKILL_ARCHIVE_MISMATCH");
            var file =
                    SkillWorkspaceFiles.file(
                            entry.path("path").asText(),
                            Arrays.copyOfRange(data, offset, offset + length));
            if (!file.path("sha256").equals(entry.path("sha256")))
                throw fail(409, "SKILL_ARCHIVE_MISMATCH");
            files.add(file);
            offset += length;
        }
        if (offset != data.length || !hash(files).equals(hash))
            throw fail(409, "SKILL_ARCHIVE_MISMATCH");
        return portable(files);
    }

    /**
     * Never select files by hash alone, or silently downgrade a missing binary object to a historical
     * archive.
     */
    record Index(boolean raw, ArrayNode files) {}

    Index index(Connection c, WorkspacePrincipal owner, JsonNode fixed, String hash, boolean lock)
            throws Exception {
        var metadata = fixed.has("manifest") ? fixed.path("manifest") : fixed;
        var rows =
                rows(
                        c,
                        """
                        SELECT v.content_hash,d.storage_format,d.archive_hash,d.package_hash,
                               f.ordinal_no,f.file_path,f.content_digest,f.file_size,f.is_text
                          FROM studio_res_item_view r
                          JOIN studio_res_version_view v ON v.resource_id=r.id
                          JOIN studio_skill_detail d ON d.version_id=v.id
                          LEFT JOIN studio_skill_file f ON f.version_id=d.version_id
                         WHERE v.id=? AND r.id=? AND r.tenant_id=? AND r.space_id=? AND r.owner_id=?
                           AND r.kind=? AND r.deleted=FALSE ORDER BY f.ordinal_no LIMIT 129
                        """
                                + (lock ? " FOR UPDATE" : ""),
                        fixed.path("versionId").asText(),
                        fixed.path("id").asText(),
                        owner.tenantId(),
                        owner.workspaceId(),
                        owner.userId(),
                        fixed.has("manifest") ? "agent-resource" : SkillWorkspaceApi.KIND);
        if (rows.isEmpty()
                || rows.size() > SkillWorkspaceFiles.MAX_FILES
                || !hash.equals(
                        text(rows.get(0), this == PACKAGE ? "package_hash" : "archive_hash"))
                || (fixed.has("contentHash")
                        && !fixed.path("contentHash")
                                .asText()
                                .equals(text(rows.get(0), "content_hash"))))
            throw fail(409, "SKILL_FILE_INDEX_MISMATCH");
        boolean raw = rows.get(0).get("storage_format") != null;
        if ((raw && !RAW.equals(text(rows.get(0), "storage_format")))
                || (metadata.has("storageFormat")
                        && (!raw || !RAW.equals(metadata.path("storageFormat").asText()))))
            throw fail(409, "SKILL_ARCHIVE_MISMATCH");
        var index = ConfigurationStore.JSON.createArrayNode();
        for (var row : rows) {
            if (row.get("ordinal_no") == null)
                continue; // Empty drafts have a header with no children.
            long length = number(row, "file_size");
            if (number(row, "ordinal_no") != index.size()
                    || length < 0
                    || length > SkillWorkspaceFiles.MAX_FILE)
                throw fail(409, "SKILL_FILE_INDEX_MISMATCH");
            index.addObject()
                    .put("path", text(row, "file_path"))
                    .put("sha256", text(row, "content_digest"))
                    .put("size", (int) length)
                    .put("text", yes(row, "is_text"));
        }
        // A historical script package has no embedded index. The package hash still binds paths
        // and digests, and the original immutable version body must not be rewritten.
        boolean oldPackage =
                this == PACKAGE && !metadata.has("storageFormat") && !metadata.has("files");
        if (!oldPackage && !index.equals(metadata.path("files")))
            throw fail(409, "SKILL_FILE_INDEX_MISMATCH");
        return new Index(raw, index);
    }
}
