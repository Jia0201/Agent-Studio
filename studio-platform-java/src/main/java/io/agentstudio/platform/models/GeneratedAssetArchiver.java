package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.*;

/** Handles archival retry, reconciliation, quota calculation and run artifact enrichment. */
final class GeneratedAssetArchiver {
    private final ModelAssets assets;
    private final Resources resources;
    private final GeneratedAssetSpool spool;
    final Object[] locks = new Object[64];

    GeneratedAssetArchiver(ModelAssets assets, GeneratedAssetSpool spool) {
        this.assets = assets;
        this.resources = assets.resources;
        this.spool = spool;
        Arrays.setAll(locks, i -> new Object());
    }

    long used(Connection c, Accounts.Actor a, String exclude) throws Exception {
        long used = 0;
        for (var row :
                rows(
                        c,
                        "SELECT r.id,v.body_json FROM studio_res_item_view r JOIN"
                                + " studio_res_version_view v ON v.resource_id=r.id AND"
                                + " v.revision=r.revision WHERE r.kind=? AND r.tenant_id=? AND"
                                + " r.space_id=? AND r.owner_id=? AND r.deleted=FALSE",
                        ModelAssets.KIND,
                        a.tenantId(),
                        a.spaceId(),
                        a.userId()))
            if (!text(row, "id").equals(exclude)) {
                var body = ConfigurationStore.JSON.readTree(text(row, "body_json"));
                if (!body.path("status").asText().equals("upload_failed"))
                    used += body.has("reservedBytes")
                            ? body.path("reservedBytes").asLong()
                            : body.path("size").asLong();
            }
        return used;
    }

    JsonNode retry(Accounts.Actor actor, String id) throws Exception {
        synchronized (locks[Math.floorMod(id.hashCode(), locks.length)]) {
            var original = resources.db.read(c -> assets.record(c, actor, id, null, false));
            if (!original.path("source").asText().equals("generated"))
                throw fail(409, "ASSET_REUPLOAD_REQUIRED");
            if (original.path("status").asText().equals("ready")) {
                resources.db.tx(
                        c -> {
                            resources.writeContext(c, actor);
                            refreshRun(c, actor, original);
                            return null;
                        });
                spool.cleanup(original);
                return ModelAssets.publicView(original);
            }
            String claim = Jdbc.id();
            var claimed =
                    resources.db.tx(
                            c -> {
                                resources.writeContext(c, actor);
                                var current = resources.get(c, actor, ModelAssets.KIND, id, null, true);
                                assets.session(c, actor, current.path("sessionId").asText());
                                if (!current.path("source").asText().equals("generated"))
                                    throw fail(403, "ASSET_SOURCE_MISMATCH");
                                var owner =
                                        one(
                                                c,
                                                "SELECT id FROM studio_model_run_view WHERE id=? AND"
                                                    + " tenant_id=? AND space_id=? AND user_id=?",
                                                current.path("runId").asText(),
                                                actor.tenantId(),
                                                actor.spaceId(),
                                                actor.userId());
                                if (owner == null) throw fail(404, "MODEL_RUN_NOT_FOUND");
                                if (current.path("status").asText().equals("archiving")
                                        && System.currentTimeMillis()
                                                        - current.path("archiveStartedAt").asLong()
                                                < 60000)
                                    throw fail(409, "ASSET_ARCHIVE_IN_PROGRESS");
                                if (!Set.of("archive_failed", "archiving")
                                        .contains(current.path("status").asText()))
                                    throw fail(409, "ASSET_ARCHIVE_NOT_APPLICABLE");
                                var body = (ObjectNode) current.deepCopy();
                                Resources.strip(body);
                                body.put("status", "archiving")
                                        .put("archiveAttemptId", claim)
                                        .put("archiveStartedAt", System.currentTimeMillis());
                                return resources.save(
                                        c, actor, ModelAssets.KIND, id, body, current.path("revision").asLong());
                            });
            try (var opened = spool.openSourceFile(actor, claimed)) {
                Path file = opened.path();
                long size = ModelMediaFiles.size(file, assets.maxBytes);
                var info = ModelMediaFiles.inspect(file, "application/octet-stream", assets.maxBytes);
                GeneratedAssetSpool.checkCategory(claimed, info);
                String hash = ModelMediaFiles.digest(file);
                if (!claimed.path("sha256").asText().isBlank() && !hash.equals(claimed.path("sha256").asText()))
                    throw fail(409, "ASSET_HASH_MISMATCH");
                ObjectNode newSource =
                        !claimed.path("spoolFormat").asText().equals("binary-v1") ? spool.spoolFile(actor, file) : null;
                String oldSpool = claimed.path("spoolKey").asText();
                boolean[] saving = {false};
                JsonNode prepared;
                try {
                    prepared =
                            resources.db.tx(
                                    c -> {
                                        var current = claimed(c, actor, id, claim);
                                        if (used(c, actor, id) + size > assets.quotaBytes)
                                            throw fail(413, "ASSET_QUOTA_EXCEEDED");
                                        var body = (ObjectNode) current.deepCopy();
                                        Resources.strip(body);
                                        if (newSource != null) body.setAll(newSource);
                                        body.put("mime", info.mime())
                                                .put(
                                                        "name",
                                                        current.path("name")
                                                                .asText()
                                                                .replaceFirst(
                                                                        "\\.[^.]*$",
                                                                        GeneratedAssetSpool.extension(info.mime())))
                                                .put("size", size)
                                                .put("reservedBytes", size)
                                                .put("sha256", hash)
                                                .put(
                                                        "objectKey",
                                                        "model-assets/"
                                                                + actor.tenantId()
                                                                + "/"
                                                                + actor.spaceId()
                                                                + "/"
                                                                + actor.userId()
                                                                + "/"
                                                                + current.path("sessionId").asText()
                                                                + "/"
                                                                + hash);
                                        if (info.width() > 0)
                                            body.put("width", info.width()).put("height", info.height());
                                        saving[0] = true;
                                        return resources.save(
                                                c, actor, ModelAssets.KIND, id, body, current.path("revision").asLong());
                                    });
                } catch (Exception e) {
                    if (newSource != null && !saving[0])
                        Files.deleteIfExists(spool.path(newSource.path("spoolKey").asText()));
                    throw e;
                }
                if (newSource != null)
                    try {
                        Files.deleteIfExists(spool.path(oldSpool));
                    } catch (IOException ignored) {
                    }
                if (assets.blobs == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
                assets.blobs.putFile(prepared.path("objectKey").asText(), file, info.mime());
                try (var verified = assets.readFile(actor, prepared)) {
                    if (Files.size(verified.path()) != size
                            || !ModelMediaFiles.digest(verified.path()).equals(hash))
                        throw fail(409, "ASSET_ARCHIVE_MISMATCH");
                }
                var ready =
                        resources.db.tx(
                                c -> {
                                    var current = claimed(c, actor, id, claim);
                                    var body = (ObjectNode) current.deepCopy();
                                    Resources.strip(body);
                                    body.put("status", "ready");
                                    body.remove("archiveError");
                                    var saved =
                                            resources.save(
                                                    c, actor, ModelAssets.KIND, id, body, current.path("revision").asLong());
                                    refreshRun(c, actor, saved);
                                    return saved;
                                });
                spool.cleanup(ready);
                return ModelAssets.publicView(ready);
            } catch (Exception failure) {
                try {
                    resources.db.tx(
                            c -> {
                                var current = claimed(c, actor, id, claim);
                                var body = (ObjectNode) current.deepCopy();
                                Resources.strip(body);
                                body.put("status", "archive_failed")
                                        .put(
                                                "archiveError",
                                                failure instanceof ConfigurationStore.Failure f
                                                        ? f.getMessage()
                                                        : "ASSET_ARCHIVE_UNAVAILABLE");
                                resources.save(c, actor, ModelAssets.KIND, id, body, current.path("revision").asLong());
                                return null;
                            });
                } catch (Exception ignored) {
                }
                if (failure instanceof ConfigurationStore.Failure f) throw f;
                throw fail(503, "ASSET_ARCHIVE_UNAVAILABLE");
            }
        }
    }

    JsonNode reconcile(Accounts.Actor actor, String id) throws Exception {
        synchronized (locks[Math.floorMod(id.hashCode(), locks.length)]) {
            var current = resources.db.read(c -> assets.record(c, actor, id, null, false));
            if (current.path("status").asText().equals("ready"))
                return ModelAssets.publicView(current);
            if (!current.path("status").asText().equals("archive_failed"))
                throw fail(409, "ASSET_ARCHIVE_IN_PROGRESS");
            if (!current.has("objectKey") || current.path("sha256").asText().isBlank())
                return ModelAssets.publicView(current);
            try (var verified = assets.readFile(actor, current)) {}
            var ready =
                    resources.db.tx(
                            c -> {
                                resources.writeContext(c, actor);
                                var latest = assets.record(c, actor, id, null, false);
                                if (!latest.path("revision").equals(current.path("revision")))
                                    throw fail(409, "ASSET_STATE_CHANGED");
                                var body = (ObjectNode) latest.deepCopy();
                                Resources.strip(body);
                                body.put("status", "ready");
                                body.remove("archiveError");
                                var saved =
                                        resources.save(
                                                c, actor, ModelAssets.KIND, id, body, latest.path("revision").asLong());
                                refreshRun(c, actor, saved);
                                return saved;
                            });
            spool.cleanup(ready);
            return ModelAssets.publicView(ready);
        }
    }

    JsonNode claimed(Connection c, Accounts.Actor actor, String id, String claim) throws Exception {
        resources.writeContext(c, actor);
        var current = resources.get(c, actor, ModelAssets.KIND, id, null, true);
        if (!current.path("status").asText().equals("archiving")
                || !current.path("archiveAttemptId").asText().equals(claim))
            throw fail(409, "ASSET_ARCHIVE_STATE_CHANGED");
        return current;
    }

    ArrayNode views(Connection c, Accounts.Actor actor, String run, String attempt, JsonNode result)
            throws Exception {
        var out = ConfigurationStore.JSON.createArrayNode();
        if (!result.path("artifacts").isArray() || result.path("artifacts").size() > 32) return out;
        var ids = new ArrayList<String>();
        result.path("artifacts").forEach(v -> ids.add(v.path("id").asText()));
        if (ids.isEmpty()) return out;
        var args = new ArrayList<Object>(List.of(ModelAssets.KIND, actor.tenantId(), actor.spaceId(), actor.userId()));
        args.addAll(ids);
        var found = new HashMap<String, JsonNode>();
        for (var row :
                rows(
                        c,
                        "SELECT r.id,r.revision,v.body_json FROM studio_res_item_view r JOIN"
                                + " studio_res_version_view v ON v.resource_id=r.id AND"
                                + " v.revision=r.revision WHERE r.kind=? AND r.tenant_id=? AND"
                                + " r.space_id=? AND r.owner_id=? AND r.deleted=FALSE AND r.id IN ("
                                + String.join(",", Collections.nCopies(ids.size(), "?"))
                                + ")",
                        args.toArray())) {
            var body = (ObjectNode) ConfigurationStore.JSON.readTree(text(row, "body_json"));
            if (body.path("runId").asText().equals(run) && body.path("attemptId").asText().equals(attempt)) {
                body.put("id", text(row, "id")).put("revision", number(row, "revision"));
                found.put(text(row, "id"), ModelAssets.publicView(body));
            }
        }
        for (String id : ids) if (found.containsKey(id)) out.add(found.get(id));
        return out;
    }

    void refreshRun(Connection c, Accounts.Actor actor, JsonNode asset) throws Exception {
        String run = asset.path("runId").asText(), attempt = asset.path("attemptId").asText();
        var current =
                one(
                        c,
                        "SELECT"
                            + " id,tenant_id,space_id,user_id,conversation_id,turn_id,side,status,attempt_id,snapshot_json,previous_attempts_json,request_json,output_text,result_json,usage_json,error_code,event_seq,owner_epoch,created_at,ended_at"
                            + " FROM studio_model_run_view WHERE id=? AND tenant_id=? AND space_id=?"
                            + " AND user_id=? FOR UPDATE",
                        run, actor.tenantId(), actor.spaceId(), actor.userId());
        if (current == null
                || !text(current, "attempt_id").equals(attempt)
                || !text(current, "status").equals("succeeded")) return;
        var result = (ObjectNode) ModelConversations.parse(text(current, "result_json"));
        var images = views(c, actor, run, attempt, result);
        boolean ready = !images.isEmpty();
        for (var image : images) ready &= image.path("status").asText().equals("ready");
        if (ready) {
            result.put("assetStatus", "ready");
            result.set("artifacts", images);
            update(
                    c,
                    "UPDATE studio_model_run_view SET result_json=?,error_code=CASE WHEN error_code"
                        + " IN ('IMAGE_ARCHIVE_FAILED','AUDIO_ARCHIVE_FAILED','VIDEO_ARCHIVE_FAILED')"
                        + " THEN NULL ELSE error_code END WHERE id=? AND attempt_id=?",
                    Jdbc.document(c, json(result)),
                    run,
                    attempt);
        }
    }

    JsonNode enrich(Connection c, Accounts.Actor actor, ObjectNode view) throws Exception {
        if (!Set.of("image", "image-edit", "tts", "video")
                .contains(view.at("/snapshot/operation").asText())) return view;
        view.set(
                "artifacts",
                views(c, actor, view.path("id").asText(), view.path("attemptId").asText(), view.path("result")));
        return view;
    }
}
