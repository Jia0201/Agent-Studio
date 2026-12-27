package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.identity.AccountAssets;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.security.MessageDigest;

/** Immutable private PNG assets. An upload never replaces another version's icon. */
public final class AgentIconsApi {
    private static final ContractValidator ICON =
            new ContractValidator("agent-definition.v1.schema.json", "icon");

    final Accounts accounts;
    final Resources resources;
    final AccountAssets.Blobs blobs;

    public AgentIconsApi(Accounts accounts, Resources resources, AccountAssets.Blobs blobs) {
        this.accounts = accounts;
        this.resources = resources;
        this.blobs = blobs;
    }

    private static String prefix(Accounts.Actor a) {
        return "agent-icons/" + a.tenantId() + "/" + a.spaceId() + "/" + a.userId() + "/";
    }

    private static void access(Resources r, Accounts.Actor a) throws Exception {
        r.db.read(
                c -> {
                    var active =
                            one(
                                    c,
                                    Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                                    a.userId(),
                                    a.spaceId());
                    if (active == null || !text(active, "tenant_id").equals(a.tenantId()))
                        throw fail(403, "WORKSPACE_FORBIDDEN");
                    return null;
                });
    }

    private static String digest(byte[] bytes) throws Exception {
        return ContentDigests.sha256(bytes);
    }

    JsonNode upload(Accounts.Actor a, byte[] source) throws Exception {
        access(resources, a);
        if (blobs == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
        accounts.rate("agent-icon:" + a.userId(), 20);
        byte[] clean;
        try {
            clean = AccountAssets.image(source);
        } catch (ConfigurationStore.Failure e) {
            throw fail(e.status, e.getMessage().replace("AVATAR", "AGENT_ICON"));
        }
        String key = prefix(a) + id() + ".png";
        // Remote storage I/O is outside the SQL transaction. Failed verification creates no asset
        // reference.
        try {
            blobs.put(key, clean);
            if (!MessageDigest.isEqual(clean, blobs.get(key)))
                throw fail(409, "AGENT_ICON_CONTENT_MISMATCH");
        } catch (ConfigurationStore.Failure e) {
            throw e;
        } catch (Exception e) {
            throw fail(503, "AGENT_ICON_STORAGE_UNAVAILABLE");
        }
        var saved =
                resources.db.tx(
                        c ->
                                resources.save(
                                        c,
                                        a,
                                        "agent-icon",
                                        null,
                                        ConfigurationStore.JSON
                                                .createObjectNode()
                                                .put("objectKey", key)
                                                .put("sha256", digest(clean))
                                                .put("bytes", clean.length)
                                                .put("contentType", "image/png"),
                                        null));
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("kind", "upload")
                .put("assetId", saved.path("id").asText());
    }

    byte[] read(Accounts.Actor a, String id) throws Exception {
        access(resources, a);
        RequestFields.uuid(id);
        var ref = resources.get(a, "agent-icon", id);
        if (blobs == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
        String key = ref.path("objectKey").asText();
        if (!key.startsWith(prefix(a))
                || !key.substring(prefix(a).length()).matches("[0-9a-f-]{36}\\.png"))
            throw fail(403, "AGENT_ICON_FORBIDDEN");
        byte[] bytes;
        try {
            bytes = blobs.get(key);
        } catch (Exception e) {
            throw fail(503, "AGENT_ICON_STORAGE_UNAVAILABLE");
        }
        if (bytes == null
                || bytes.length != ref.path("bytes").asInt()
                || !digest(bytes).equals(ref.path("sha256").asText()))
            throw fail(409, "AGENT_ICON_CONTENT_MISMATCH");
        return bytes;
    }

    /**
     * Invoke for every application/member icon before saving either legacy or canonical
     * definitions.
     */
    public static void validate(Resources resources, Accounts.Actor actor, JsonNode icon)
            throws Exception {
        if (icon == null || icon.isMissingNode()) return;
        if (icon.path("kind").asText().equals("builtin")) {
            fields(icon, "kind", "name");
            if (!ICON.valid(icon)) throw fail(400, "INVALID_AGENT_ICON");
            return;
        }
        if (!icon.path("kind").asText().equals("upload")) throw fail(400, "INVALID_AGENT_ICON");
        fields(icon, "kind", "assetId");
        access(resources, actor);
        resources.get(actor, "agent-icon", RequestFields.uuid(required(icon, "assetId", 64)));
    }

    public HttpApi.Result image(HttpExchange x, Accounts.Actor owner, String assetId)
            throws Exception {
        x.getResponseHeaders().set("Cache-Control", "private, no-store");
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        return HttpApi.ok(new HttpApi.Binary(read(owner, assetId), "image/png"));
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor a) throws Exception {
        String path = x.getRequestURI().getPath(), method = x.getRequestMethod();
        if (path.equals("/api/agent-icons") && method.equals("POST"))
            return new HttpApi.Result(201, upload(a, AccountAssets.multipart(x)));
        if (path.matches("/api/agent-icons/[^/]+") && method.equals("GET"))
            return image(x, a, path.substring(path.lastIndexOf('/') + 1));
        return null;
    }
}
