package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.sql.Connection;

/** Scope idempotency to the actor and workspace, committing the result with the resource. */
public record ResourceMutations(Resources resources) {
    public interface Mutation {
        JsonNode run(Connection c) throws Exception;
    }

    static void validateKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,120}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
    }

    public JsonNode once(
            Accounts.Actor a, String scope, String key, JsonNode input, Mutation mutation)
            throws Exception {
        validateKey(key);
        String scoped = Passwords.digest(a.tenantId() + ":" + a.spaceId() + ":" + scope),
                digest = Passwords.digest(json(input));
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var old =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                        + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                                    a.userId(),
                                    scoped,
                                    key);
                    if (old != null) {
                        if (!text(old, "digest").equals(digest))
                            throw fail(409, "IDEMPOTENCY_CONFLICT");
                        return ConfigurationStore.JSON.readTree(text(old, "response_json"));
                    }
                    var result = mutation.run(c);
                    update(
                            c,
                            "INSERT INTO studio_biz_request_view"
                                + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                + " (?,?,?,?,?)",
                            a.userId(),
                            scoped,
                            key,
                            digest,
                            io.agentstudio.platform.persistence.Jdbc.document(c,json(result)));
                    return result;
                });
    }
}
