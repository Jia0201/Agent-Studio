package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.util.concurrent.Callable;

/** Claim a single potentially billable turn before dispatch. Never store an unverified model reply. */
final class A2uiGenerationReceipt {
    private static final String UNKNOWN = "BUILDER_DELIVERY_RESULT_UNKNOWN";
    private final Resources resources;
    private final Accounts.Actor actor;
    private final String scope;
    private final String key;

    A2uiGenerationReceipt(Resources resources, Accounts.Actor actor, String key) {
        this.resources = resources;
        this.actor = actor;
        this.scope = Passwords.digest("a2ui-design/" + actor.tenantId() + "/" + actor.spaceId());
        this.key = RequestFields.requestKey(key);
    }

    private String aad(String digest) {
        return "a2ui-design/" + actor.userId() + "/" + scope + "/" + key + "/" + digest;
    }

    /** A missing receipt is not authorization to submit a new, potentially billable turn. */
    ObjectNode read() throws Exception {
        var receipt = resources.db.read(c -> lookup(c, null));
        if (receipt == null) throw fail(404, "A2UI_GENERATION_NOT_FOUND");
        return receipt;
    }

    private ObjectNode lookup(Connection c, String expectedDigest) throws Exception {
        var previous = one(c, """
                SELECT digest,response_json FROM studio_biz_request_view
                WHERE actor_id=? AND scope_id=? AND request_key=?
                """ + (expectedDigest == null ? "" : " FOR UPDATE"), actor.userId(), scope, key);
        if (previous == null) return null;
        String digest = text(previous, "digest");
        if (expectedDigest != null && !expectedDigest.equals(digest))
            throw fail(409, "IDEMPOTENCY_CONFLICT");
        var saved = JSON.readTree(text(previous, "response_json"));
        return switch (saved.path("status").asText()) {
            case "succeeded" -> (ObjectNode) JSON.readTree(
                    resources.decrypt(saved.path("encrypted").asText(), aad(digest)));
            case "failed" -> throw fail(saved.path("http").asInt(), saved.path("code").asText());
            default -> throw fail(409, UNKNOWN);
        };
    }

    ObjectNode once(JsonNode request, Callable<ObjectNode> generate) throws Exception {
        String digest = Passwords.digest(json(JSON.convertValue(request, Object.class)));
        var previous = reserve(digest);
        if (previous != null) return previous;
        try {
            var result = generate.call();
            finish(digest, JSON.createObjectNode().put("status", "succeeded")
                    .put("encrypted", resources.encrypt(json(result), aad(digest))));
            return result;
        } catch (Failure failure) {
            var code = failure.getMessage();
            // A result deadline can expire after the gateway accepted the turn.
            if (code == null || !code.matches("[A-Z0-9_]{1,96}") || UNKNOWN.equals(code)
                    || "BUILDER_RESULT_TIMEOUT".equals(code))
                throw fail(409, UNKNOWN);
            finish(digest, JSON.createObjectNode().put("status", "failed")
                    .put("http", failure.status).put("code", code));
            throw failure;
        } catch (Exception unknown) {
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(409, UNKNOWN);
        }
    }

    private ObjectNode reserve(String digest) throws Exception {
        return resources.db.tx(c -> {
            resources.writeContext(c, actor);
            var previous = lookup(c, digest);
            if (previous != null) return previous;
            update(c, """
                    INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                    VALUES (?,?,?,?,?)
                    """, actor.userId(), scope, key, digest,
                    document(c, json(JSON.createObjectNode().put("status", "pending"))));
            audit(c, actor, "a2ui.design.admitted", key);
            return null;
        });
    }

    private void finish(String digest, ObjectNode receipt) throws Exception {
        resources.db.tx(c -> {
            if (update(c, """
                    UPDATE studio_biz_request_view SET response_json=?
                    WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                    """, document(c, json(receipt)), actor.userId(), scope, key, digest) != 1)
                throw fail(409, UNKNOWN);
            audit(c, actor, "a2ui.design." + receipt.path("status").asText(), key);
            return null;
        });
    }
}
