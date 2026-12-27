package io.agentstudio.platform.evaluation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.resources.Resources;

import java.sql.Connection;

/** A durable claim precedes external work. A lost acknowledgement never authorizes another turn. */
final class EvaluationReceipts {
    private final Resources resources;
    private final String instance = id();

    EvaluationReceipts(Resources resources) {
        this.resources = resources;
    }

    record Key(Actor actor, String action, String scope, String key) {
        static Key of(Actor actor, String action, String key) throws Exception {
            return new Key(actor, action,
                    hash("evaluation/" + action + "/" + actor.tenantId() + "/" + actor.spaceId()), key);
        }

        String aad(String digest) {
            return "evaluation/" + actor.userId() + "/" + scope + "/" + key + "/" + digest;
        }
    }

    private ObjectNode read(Connection c, Key k, String expected) throws Exception {
        var row = one(c, """
                SELECT digest,response_json FROM studio_biz_request_view
                WHERE actor_id=? AND scope_id=? AND request_key=?
                """, k.actor().userId(), k.scope(), k.key());
        if (row == null) return null;
        String digest = text(row, "digest");
        if (expected != null && !expected.equals(digest)) throw fail(409, "IDEMPOTENCY_CONFLICT");
        ObjectNode result = (ObjectNode) JSON.readTree(text(row, "response_json"));
        if (result.has("encrypted"))
            return (ObjectNode) JSON.readTree(resources.decrypt(result.get("encrypted").asText(), k.aad(digest)));
        if (result.has("instance") && !instance.equals(result.remove("instance").asText()))
            return status(k, "unknown").put("code", "EVALUATION_RESULT_UNKNOWN");
        return result;
    }

    ObjectNode lookup(Key k, String expected) throws Exception {
        return resources.db.read(c -> read(c, k, expected));
    }

    static ObjectNode status(Key k, String status) {
        return JSON.createObjectNode().put("request_id", k.key()).put("status", status);
    }

    ObjectNode claim(Key k, String digest) throws Exception {
        return resources.db.tx(c -> {
            resources.writeContext(c, k.actor());
            ObjectNode prior = read(c, k, digest);
            if (prior != null) return prior;
            ObjectNode payload = k.action().equals("approval") ? JSON.createObjectNode().put("approved", true)
                    : status(k, "running").put("instance", instance);
            update(c, """
                    INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                    VALUES (?,?,?,?,?)
                    """, k.actor().userId(), k.scope(), k.key(), digest, document(c, json(payload)));
            audit(c, k.actor(), "evaluation." + k.action() + ".accepted", k.key());
            return null;
        });
    }

    void progress(Key k, String digest, int completed, int total) throws Exception {
        var state = status(k, "running").put("instance", instance)
                .put("completed_cases", completed).put("total_cases", total);
        resources.db.tx(c -> {
            if (update(c, """
                    UPDATE studio_biz_request_view SET response_json=?
                    WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                    """, document(c, json(state)), k.actor().userId(), k.scope(), k.key(), digest) != 1)
                throw fail(409, "EVALUATION_RESULT_UNKNOWN");
            return null;
        });
    }

    void finish(Key k, String digest, ObjectNode saved) throws Exception {
        boolean generated = k.action().equals("generation") && saved.has("items");
        var record = generated ? JSON.createObjectNode()
                .put("encrypted", resources.encrypt(json(saved), k.aad(digest))) : saved;
        resources.db.tx(c -> {
            if (update(c, """
                    UPDATE studio_biz_request_view SET response_json=?
                    WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                    """, document(c, json(record)), k.actor().userId(), k.scope(), k.key(), digest) != 1)
                throw fail(409, "EVALUATION_RESULT_UNKNOWN");
            audit(c, k.actor(), "evaluation." + k.action() + "." + saved.path("status").asText("completed"), k.key());
            return null;
        });
    }
}
