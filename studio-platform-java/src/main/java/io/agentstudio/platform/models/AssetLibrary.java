package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.DirectoryPageSize;

import java.sql.Connection;
import java.time.Instant;
import java.util.*;

/** Current private images and audio across the owner's model asset sessions. */
public final class AssetLibrary {
    private static final ContractValidator PIN =
            new ContractValidator("asset-analysis.v1.schema.json", "pin");
    private static final List<String> FIELDS = List.of(
            "id", "sessionId", "revision", "versionId", "sha256", "mime", "size", "name",
            "status", "createdAt", "source", "width", "height");

    // body_json is the immutable value root. Only the direct children describe the asset.
    // Filter before LIMIT so failed attempts, thumbnails and videos never consume page slots.
    private static final String PAGE = """
            SELECT r.id, r.created_at, r.revision, v.id AS version_id, v.body_json
              FROM studio_res_item_view r
              JOIN studio_res_version_view v ON v.resource_id=r.id AND v.revision=r.revision
              JOIN studio_model_asset_session_view s
                ON s.id=JSON_VALUE(v.body_json,'$.sessionId') AND s.tenant_id=r.tenant_id
               AND s.space_id=r.space_id AND s.user_id=r.owner_id
              JOIN studio_value_node st ON st.parent_id=v.body_json AND st.field_name='status'
               AND st.value_type='string' AND st.value_text='ready'
              JOIN studio_value_node mt ON mt.parent_id=v.body_json AND mt.field_name='mime'
               AND mt.value_type='string'
             WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.kind=? AND r.deleted=FALSE
               AND ((JSON_VALUE(v.body_json,'$.category')='images' AND mt.value_text LIKE 'image/%')
                 OR (JSON_VALUE(v.body_json,'$.category')='audios' AND mt.value_text LIKE 'audio/%'))
            """;

    private final ModelAssets assets;

    public AssetLibrary(ModelAssets assets) {
        this.assets = Objects.requireNonNull(assets);
    }

    public ObjectNode list(Accounts.Actor actor, int limit, String cursor) throws Exception {
        if (limit < 1 || limit > DirectoryPageSize.MAX) throw fail(400, "INVALID_PAGE_SIZE");
        return assets.resources.db.read(c -> {
            assets.access(c, actor);
            var args = new ArrayList<Object>(List.of(
                    actor.tenantId(), actor.spaceId(), actor.userId(), ModelAssets.KIND));
            String after = "";
            if (cursor != null) {
                // A soft delete retains the item and its creation time, keeping cursors stable.
                if (!cursor.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"))
                    throw fail(400, "INVALID_PAGE_CURSOR");
                var anchor = one(c, """
                        SELECT created_at FROM studio_res_item_view
                         WHERE tenant_id=? AND space_id=? AND owner_id=? AND kind=? AND id=?
                        """, actor.tenantId(), actor.spaceId(), actor.userId(), ModelAssets.KIND, cursor);
                if (anchor == null) throw fail(400, "INVALID_PAGE_CURSOR");
                long time = number(anchor, "created_at");
                after = " AND (r.created_at < ? OR (r.created_at = ? AND r.id < ?))";
                Collections.addAll(args, time, time, cursor);
            }
            args.add(limit + 1);
            var page = rows(c, PAGE + after + " ORDER BY r.created_at DESC, r.id DESC LIMIT ?",
                    args.toArray());
            var result = JSON.createObjectNode();
            var items = result.putArray("items");
            for (int i = 0; i < Math.min(limit, page.size()); i++) {
                var row = page.get(i);
                var asset = (ObjectNode) JSON.readTree(text(row, "body_json"));
                asset.put("id", text(row, "id")).put("versionId", text(row, "version_id"))
                        .put("revision", number(row, "revision"))
                        .put("createdAt", Instant.ofEpochMilli(number(row, "created_at")).toString());
                items.add(view(asset));
            }
            if (page.size() > limit) result.put("nextCursor", text(page.get(limit - 1), "id"));
            else result.putNull("nextCursor");
            return result;
        });
    }

    private static ObjectNode view(JsonNode asset) {
        var result = ModelAssets.publicView(asset).retain(FIELDS);
        if (!Set.of("generated", "upload", "uploaded").contains(result.path("source").asText()))
            result.remove("source");
        return result;
    }

    private static void validate(JsonNode pin) {
        if (!PIN.valid(pin) || !pin.path("revision").isIntegralNumber())
            throw fail(400, "INVALID_ASSET_PIN");
    }

    private static void match(JsonNode asset, JsonNode pin) {
        String mime = asset.path("mime").asText();
        String category = asset.path("category").asText();
        if (!(category.equals("images") && mime.startsWith("image/")
                || category.equals("audios") && mime.startsWith("audio/")))
            throw fail(404, "ASSET_NOT_FOUND");
        if (!asset.path("status").asText().equals("ready")) throw fail(409, "ASSET_NOT_READY");
        if (asset.path("revision").asLong() != pin.path("revision").asLong()
                || !asset.path("versionId").equals(pin.path("versionId"))
                || !asset.path("sessionId").equals(pin.path("sessionId"))
                || !asset.path("sha256").equals(pin.path("sha256")))
            throw fail(409, "ASSET_PIN_MISMATCH");
    }

    private JsonNode current(Connection c, Accounts.Actor actor, JsonNode pin) throws Exception {
        validate(pin);
        var asset = assets.resources.get(c, actor, ModelAssets.KIND, pin.get("id").textValue(),
                null, !c.getAutoCommit());
        assets.session(c, actor, asset.path("sessionId").asText());
        return asset;
    }

    private JsonNode ready(Connection c, Accounts.Actor actor, JsonNode pin) throws Exception {
        var asset = current(c, actor, pin);
        if ("deleted".equals(asset.path("status").asText())) throw fail(404, "ASSET_NOT_FOUND");
        match(asset, pin);
        return asset;
    }

    public ObjectNode requireReady(Connection c, Accounts.Actor actor, JsonNode pin) throws Exception {
        return view(ready(c, actor, pin));
    }

    public ObjectNode requireReady(Accounts.Actor actor, JsonNode pin) throws Exception {
        return assets.resources.db.read(c -> requireReady(c, actor, pin));
    }

    /** No database lock or connection spans object storage I/O. Recheck before releasing bytes. */
    public byte[] read(Accounts.Actor actor, JsonNode pin, long maxBytes) throws Exception {
        var asset = assets.resources.db.read(c -> ready(c, actor, pin));
        long size = asset.path("size").asLong();
        if (size < 1 || size > maxBytes || size > 32L * 1024 * 1024)
            throw fail(413, "ASSET_TOO_LARGE");
        var bytes = assets.bytes(actor, asset);
        requireReady(actor, pin);
        return bytes;
    }

    public JsonNode delete(Accounts.Actor actor, JsonNode pin) throws Exception {
        return assets.resources.db.tx(c -> {
            assets.resources.writeContext(c, actor);
            var head = current(c, actor, pin);
            String id = head.path("id").asText();
            long revision = head.path("revision").asLong();
            if ("deleted".equals(head.path("status").asText())) {
                // Only the immediate predecessor can have produced this deletion.
                if (revision - 1 != pin.path("revision").asLong())
                    throw fail(409, "ASSET_PIN_MISMATCH");
                match(assets.resources.get(c, actor, ModelAssets.KIND, id, revision - 1, true), pin);
            } else {
                match(head, pin);
                var body = (ObjectNode) head.deepCopy();
                Resources.strip(body);
                body.put("status", "deleted");
                assets.resources.save(c, actor, ModelAssets.KIND, id, body, revision);
            }
            return node(Map.of("id", id, "status", "deleted"));
        });
    }
}
