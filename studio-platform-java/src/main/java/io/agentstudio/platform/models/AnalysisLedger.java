package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Encrypted, owner-scoped idempotency receipts. A stale worker never re-dispatches a request. */
final class AnalysisLedger {
    private static final List<String> PARTS = List.of("ocr", "vision");
    private final Resources resources;

    AnalysisLedger(Resources resources) { this.resources = resources; }

    record Key(String actor, String scope, String id) {
        String aad(String digest) { return "asset-analysis/1/" + actor + "/" + scope + "/" + id + "/" + digest; }
    }

    static Key key(Accounts.Actor actor, String source, String requestId) {
        return new Key(actor.userId(), Passwords.digest("asset-analysis/v1/" + actor.tenantId()
                + "/" + actor.spaceId() + "/" + source), requestId);
    }

    private Map<String, Object> row(Connection c, Key key, boolean lock) throws Exception {
        return one(c, """
                SELECT digest,response_json FROM studio_biz_request_view
                WHERE actor_id=? AND scope_id=? AND request_key=?
                """ + (lock ? " FOR UPDATE" : ""), key.actor, key.scope, key.id);
    }

    private ObjectNode read(Key key, Map<String, Object> row) throws Exception {
        var result = decrypt(key, row);
        if (Instant.parse(result.get("createdAt").asText()).isBefore(Instant.now().minusSeconds(300))) {
            for (String name : PARTS) if (active(result, name))
                result.putObject(name).put("status", "unknown").put("error", "ANALYSIS_UNKNOWN");
        }
        return result;
    }

    private ObjectNode decrypt(Key key, Map<String, Object> row) throws Exception {
        if (row == null) throw fail(404, "ANALYSIS_NOT_FOUND");
        var envelope = JSON.readTree(text(row, "response_json"));
        String raw = resources.decrypt(envelope.get("result").textValue(), key.aad(text(row, "digest")));
        return (ObjectNode) JSON.readTree(raw);
    }

    private Object seal(Connection c, Key key, String digest, ObjectNode result) throws Exception {
        String cipher = resources.encrypt(json(result), key.aad(digest));
        return Jdbc.document(c, json(Map.of("result", cipher)));
    }

    static boolean active(JsonNode record, String name) {
        return "running".equals(record.path(name).path("status").asText());
    }

    record Reservation(boolean fresh, ObjectNode receipt) {}

    Reservation reserve(Accounts.Actor actor, Key key, JsonNode request) throws Exception {
        var signature = JSON.createObjectNode();
        for (String field : List.of("mode", "deploymentId", "prompt"))
            if (request.has(field)) signature.set(field, request.get(field));
        String digest = Passwords.digest(json(signature));
        return resources.db.tx(c -> {
            resources.writeContext(c, actor);
            var prior = row(c, key, true);
            if (prior != null) {
                if (!text(prior, "digest").equals(digest)) throw fail(409, "IDEMPOTENCY_CONFLICT");
                return new Reservation(false, read(key, prior));
            }
            var receipt = JSON.createObjectNode().put("requestId", key.id)
                    .put("createdAt", Instant.now().toString()).put("mode", request.get("mode").asText());
            if (request.has("prompt")) {
                receipt.set("prompt", request.get("prompt"));
                receipt.set("deploymentId", request.get("deploymentId"));
            }
            for (String part : PARTS) {
                if ("both".equals(receipt.get("mode").asText()) || part.equals(receipt.get("mode").asText()))
                    receipt.putObject(part).put("status", "running");
            }
            update(c, """
                    INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                    VALUES (?,?,?,?,?)
                    """, key.actor, key.scope, key.id, digest, seal(c, key, digest, receipt));
            audit(c, actor, "asset.analysis." + receipt.path("mode").asText(), key.id);
            return new Reservation(true, receipt);
        });
    }

    ObjectNode get(Key key) throws Exception {
        return resources.db.read(c -> read(key, row(c, key, false)));
    }

    ObjectNode history(Key key) throws Exception {
        return resources.db.read(c -> {
            var response = JSON.createObjectNode();
            var items = response.putArray("items");
            for (var r : rows(c, """
                    SELECT request_key,digest,response_json FROM studio_biz_request_view
                     WHERE actor_id=? AND scope_id=? ORDER BY studio_row_id DESC LIMIT 20
                    """, key.actor, key.scope)) {
                items.add(read(new Key(key.actor, key.scope, text(r, "request_key")), r));
            }
            return response;
        });
    }

    // null part stops every branch still running. A late completion cannot replace a cancellation.
    ObjectNode finish(Key key, String part, ObjectNode value) throws Exception {
        return resources.db.tx(c -> {
            var r = row(c, key, true);
            // "unknown" is a read projection. A late response may still resolve a pending call.
            var receipt = decrypt(key, r);
            boolean changed = false;
            for (String name : PARTS) {
                if ((part == null || part.equals(name)) && active(receipt, name)) {
                    receipt.set(name, value);
                    changed = true;
                }
            }
            if (changed) {
                if (value.has("model")) receipt.set("model", value.get("model"));
                String digest = text(r, "digest");
                if (update(c, """
                        UPDATE studio_biz_request_view SET response_json=?
                         WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                        """, seal(c, key, digest, receipt), key.actor, key.scope, key.id, digest) != 1)
                    throw fail(409, "ANALYSIS_RECORD_CHANGED");
            }
            return receipt;
        });
    }
}
