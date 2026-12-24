package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.SQLException;
import java.util.*;

import javax.sql.DataSource;

/** Private immutable CP projections. Receipts track preparation, never Agent execution state. */
public final class OfficialMemoryProjection {
    static final String FILE = "studio/fixed-memory.json";
    private final Jdbc db;
    private final OfficialServiceClient official;
    private static final RuntimePreparationState.Locks LOCKS =
            new RuntimePreparationState.Locks(128);

    public OfficialMemoryProjection(DataSource source, OfficialServiceClient official) {
        this(source, official, io.agentstudio.platform.persistence.PlatformSchema.CURRENT);
    }

    public OfficialMemoryProjection(
            DataSource source,
            OfficialServiceClient official,
            io.agentstudio.platform.persistence.PlatformSchema schema) {
        this(new Jdbc(source, schema), official);
    }

    public OfficialMemoryProjection(Jdbc db, OfficialServiceClient official) {
        this.db = Objects.requireNonNull(db);
        this.official = official;
    }

    JsonNode prepare(WorkspacePrincipal runtime, String agentId, JsonNode snapshot)
            throws Exception {
        validateSnapshot(snapshot);
        RequestFields.uuid(agentId);
        var scope = official.scope(runtime);
        String tenant = required(scope, "officialTenant", 128),
                namespace = required(scope, "officialNamespace", 128);
        String owner = "namespace:" + tenant + ":" + namespace;
        String digest = Passwords.digest(json(snapshot));
        String identity =
                Passwords.digest(
                        json(
                                List.of(
                                        runtime.tenantId(),
                                        runtime.workspaceId(),
                                        runtime.userId(),
                                        agentId,
                                        tenant,
                                        namespace)));
        var result = ConfigurationStore.JSON.createObjectNode();
        var stores = result.putArray("storeIds");
        var manifest =
                result.putObject("fixedManifest").put("schemaVersion", "studio-fixed-memory/1");
        var documents = manifest.putArray("documents");
        for (var item : snapshot.path("items")) {
            String requestKey = "fixed-memory:" + item.path("resourceId").asText();
            String operation = Passwords.digest(identity + "/" + digest + "/" + requestKey);
            synchronized (LOCKS.forKey(operation)) {
                JsonNode receipt =
                        project(runtime, identity, requestKey, digest, operation, owner, item);
                String store = receipt.path("storeId").asText();
                stores.add(store);
                documents
                        .addObject()
                        .put("storeId", store)
                        .put("path", "seed.txt")
                        .put("headVersion", 1)
                        .put("contentSha256", item.path("contentSha256").asText());
            }
        }
        return result;
    }

    private JsonNode project(
            WorkspacePrincipal actor,
            String scope,
            String key,
            String digest,
            String operation,
            String owner,
            JsonNode item)
            throws Exception {
        String name = "studio_mem_" + operation.substring(0, 48);
        String description = "studio-fixed-memory/1:" + operation;
        ObjectNode initial =
                ConfigurationStore.JSON.createObjectNode().put("phase", "create_unknown");
        boolean created = claim(actor, scope, key, digest, initial);
        JsonNode receipt = read(actor, scope, key, digest);
        if (receipt.path("phase").asText().equals("create_unknown")) {
            JsonNode store;
            if (created) {
                try {
                    store =
                            official.request(
                                    actor,
                                    "POST",
                                    "/api/memory-stores",
                                    node(Map.of("name", name, "description", description)));
                } catch (Exception uncertain) {
                    throw fail(409, "MEMORY_PROJECTION_RESULT_UNKNOWN");
                }
            } else store = recoverStore(actor, name, description);
            verifyStore(store, owner, name, description);
            var next =
                    initial.deepCopy()
                            .put("phase", "store_known")
                            .put("storeId", store.path("id").asText());
            transition(actor, scope, key, digest, receipt, next);
            receipt = read(actor, scope, key, digest);
        }
        String storeId = receipt.path("storeId").asText();
        if (!storeId.matches("ms_[A-Za-z0-9_-]{1,120}"))
            throw fail(409, "MEMORY_PROJECTION_RECEIPT_INVALID");
        String storePath = "/api/memory-stores/" + storeId;
        verifyStore(readOfficial(actor, storePath), owner, name, description);
        if (receipt.path("phase").asText().equals("store_known")) {
            ObjectNode dispatched = receipt.deepCopy();
            dispatched.put("phase", "document_unknown");
            if (transition(actor, scope, key, digest, receipt, dispatched)) {
                try {
                    official.request(
                            actor,
                            "PUT",
                            storePath + "/memories/seed.txt",
                            node(
                                    Map.of(
                                            "content",
                                            item.path("text").asText(),
                                            "expectedVersion",
                                            0)));
                } catch (Exception uncertain) {
                    throw fail(409, "MEMORY_PROJECTION_RESULT_UNKNOWN");
                }
            }
            receipt = read(actor, scope, key, digest);
        }
        if (!Set.of("document_unknown", "complete").contains(receipt.path("phase").asText()))
            throw fail(409, "MEMORY_PROJECTION_RECEIPT_INVALID");
        JsonNode document = readOfficial(actor, storePath + "/memories/seed.txt");
        if (!document.path("storeId").asText().equals(storeId)
                || !document.path("path").asText().equals("seed.txt")
                || !document.path("headVersion").isIntegralNumber()
                || document.path("headVersion").asLong() != 1
                || !document.path("content").isTextual()
                || !Passwords.digest(document.path("content").asText())
                        .equals(item.path("contentSha256").asText()))
            throw fail(409, "MEMORY_PROJECTION_DRIFT");
        if (!receipt.path("phase").asText().equals("complete")) {
            ObjectNode complete = receipt.deepCopy();
            complete.put("phase", "complete");
            transition(actor, scope, key, digest, receipt, complete);
            receipt = read(actor, scope, key, digest);
        }
        if (!receipt.path("phase").asText().equals("complete"))
            throw fail(409, "MEMORY_PROJECTION_RESULT_UNKNOWN");
        return receipt;
    }

    private JsonNode recoverStore(WorkspacePrincipal actor, String name, String description)
            throws Exception {
        JsonNode found = null;
        // CP has no name index API or owner/name uniqueness. Never POST again after an uncertain
        // create.
        for (int offset = 0; offset < 10000; offset += 100) {
            var page = readOfficial(actor, "/api/memory-stores?limit=100&offset=" + offset);
            if (!page.isArray() || page.size() > 100)
                throw fail(502, "MEMORY_PROJECTION_RESPONSE_INVALID");
            for (var item : page)
                if (name.equals(item.path("name").asText())
                        && description.equals(item.path("description").asText())) {
                    if (found != null) throw fail(409, "MEMORY_PROJECTION_AMBIGUOUS");
                    found = item;
                }
            if (page.size() < 100) {
                if (found == null) throw fail(409, "MEMORY_PROJECTION_RESULT_UNKNOWN");
                return found;
            }
        }
        throw fail(409, "MEMORY_PROJECTION_RESULT_UNKNOWN");
    }

    private JsonNode readOfficial(WorkspacePrincipal actor, String path) throws Exception {
        try {
            return official.request(actor, "GET", path, null);
        } catch (Exception unavailable) {
            throw fail(409, "MEMORY_PROJECTION_RESULT_UNKNOWN");
        }
    }

    private static void verifyStore(JsonNode store, String owner, String name, String description) {
        if (!owner.equals(store.path("ownerId").asText()))
            throw fail(403, "MEMORY_PROJECTION_SCOPE_MISMATCH");
        if (!store.path("id").asText().matches("ms_[A-Za-z0-9_-]{1,120}"))
            throw fail(409, "MEMORY_PROJECTION_DRIFT");
        if (!name.equals(store.path("name").asText())
                || !description.equals(store.path("description").asText()))
            throw fail(409, "MEMORY_PROJECTION_DRIFT");
    }

    private boolean claim(
            WorkspacePrincipal actor, String scope, String key, String digest, JsonNode receipt)
            throws Exception {
        try {
            return db.tx(
                    c -> {
                        update(
                                c,
                                "INSERT INTO studio_biz_request_view"
                                    + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                    + " (?,?,?,?,?)",
                                actor.userId(),
                                scope,
                                key,
                                digest,
                                io.agentstudio.platform.persistence.Jdbc.document(
                                        c, json(receipt)));
                        return true;
                    });
        } catch (SQLException duplicate) {
            if (!Set.of("23000", "23505").contains(duplicate.getSQLState())) throw duplicate;
            return false;
        }
    }

    private JsonNode read(WorkspacePrincipal actor, String scope, String key, String digest)
            throws Exception {
        return db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                            + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                                    actor.userId(),
                                    scope,
                                    key);
                    if (row == null || !digest.equals(text(row, "digest")))
                        throw fail(409, "MEMORY_PROJECTION_CONFLICT");
                    return ConfigurationStore.JSON.readTree(text(row, "response_json"));
                });
    }

    private boolean transition(
            WorkspacePrincipal actor,
            String scope,
            String key,
            String digest,
            JsonNode previous,
            JsonNode next)
            throws Exception {
        return db.tx(
                c -> {
                    var locked =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                        + " WHERE actor_id=? AND scope_id=? AND request_key=? FOR"
                                        + " UPDATE",
                                    actor.userId(),
                                    scope,
                                    key);
                    if (locked == null
                            || !digest.equals(text(locked, "digest"))
                            || !json(previous).equals(text(locked, "response_json"))) return false;
                    return update(
                                    c,
                                    "UPDATE studio_biz_request_view SET response_json=? WHERE"
                                        + " actor_id=? AND scope_id=? AND request_key=? AND"
                                        + " digest=?",
                                    document(c, json(next)),
                                    actor.userId(),
                                    scope,
                                    key,
                                    digest)
                            == 1;
                });
    }

    static void validateSnapshot(JsonNode snapshot) throws Exception {
        fields(snapshot, "schemaVersion", "memberKey", "items");
        if (!snapshot.path("schemaVersion").asText().equals("studio-memory-snapshot/1")
                || !snapshot.path("memberKey").asText().matches("[A-Za-z0-9_-]{1,64}")
                || !snapshot.path("items").isArray()
                || snapshot.path("items").isEmpty()
                || snapshot.path("items").size() > 8) throw fail(422, "MEMORY_SNAPSHOT_INVALID");
        Set<String> ids = new HashSet<>();
        for (var item : snapshot.path("items")) {
            fields(item, "resourceId", "revision", "contentSha256", "text");
            RequestFields.uuid(item.path("resourceId").asText());
            if (!ids.add(item.path("resourceId").asText())
                    || !item.path("revision").isTextual()
                    || !item.path("revision").asText().matches("[1-9][0-9]{0,17}")
                    || !item.path("text").isTextual()
                    || item.path("text").asText().length() > 50000
                    || !item.path("contentSha256").asText().matches("[a-f0-9]{64}")
                    || !Passwords.digest(item.path("text").asText())
                            .equals(item.path("contentSha256").asText()))
                throw fail(422, "MEMORY_SNAPSHOT_INVALID");
        }
    }

    static void validateManifest(JsonNode manifest, JsonNode stores) {
        fields(manifest, "schemaVersion", "documents");
        if (!manifest.path("schemaVersion").asText().equals("studio-fixed-memory/1")
                || !manifest.path("documents").isArray()
                || manifest.path("documents").isEmpty()
                || manifest.path("documents").size() > 8
                || !stores.isArray()) throw fail(422, "MEMORY_MANIFEST_INVALID");
        Set<String> expected = new HashSet<>(), actual = new HashSet<>();
        for (var store : stores)
            if (!store.isTextual() || !expected.add(store.asText()))
                throw fail(422, "MEMORY_MANIFEST_INVALID");
        for (var document : manifest.path("documents")) {
            fields(document, "storeId", "path", "headVersion", "contentSha256");
            String id = document.path("storeId").asText();
            if (!id.matches("ms_[A-Za-z0-9_-]{1,120}")
                    || !actual.add(id)
                    || !document.path("path").asText().equals("seed.txt")
                    || !document.path("headVersion").isIntegralNumber()
                    || document.path("headVersion").asLong() != 1
                    || !document.path("contentSha256").asText().matches("[a-f0-9]{64}"))
                throw fail(422, "MEMORY_MANIFEST_INVALID");
        }
        if (!actual.equals(expected)) throw fail(422, "MEMORY_MANIFEST_INVALID");
    }
}
