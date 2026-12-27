package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import java.sql.Connection;

/** Only the encrypted result or a failure code is persisted. Admission and its audit are atomic. */
public final class SkillBuilderStore {
    private final Jdbc db;

    public SkillBuilderStore(Jdbc db) {
        this.db = db;
    }

    public record Request(AuditActor owner, String scope, String key) {}
    public record Receipt(String digest, JsonNode envelope) {}

    public Receipt read(Request request, Work<Void> authorize) throws Exception {
        return db.read(c -> {
            authorize.run(c);
            return find(c, request, false);
        });
    }

    private Receipt find(Connection c, Request request, boolean lock) throws Exception {
        var row = one(c, """
                SELECT digest,response_json FROM studio_biz_request_view
                 WHERE actor_id=? AND scope_id=? AND request_key=?
                """ + (lock ? " FOR UPDATE" : ""), request.owner().userId(), request.scope(), request.key());
        return row == null ? null : new Receipt(text(row, "digest"), JSON.readTree(text(row, "response_json")));
    }

    public Receipt reserve(Request request, String digest, Work<Void> authorize) throws Exception {
        return db.tx(c -> {
            authorize.run(c);
            Receipt prior = find(c, request, true);
            if (prior != null) return prior;
            update(c, """
                    INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                    VALUES (?,?,?,?,?)
                    """, request.owner().userId(), request.scope(), request.key(), digest,
                    document(c, json(JSON.createObjectNode().put("status", "pending"))));
            audit(c, request.owner(), "skill.builder.admitted", request.key());
            return null;
        });
    }

    public void finish(Request request, String digest, JsonNode saved, String mode, long startedAt)
            throws Exception {
        db.tx(c -> {
            write(c, request, digest, saved);
            if (mode != null) {
                var actor = request.owner();
                BuilderStore.rememberPreference(c, new WorkspacePrincipal(
                        actor.tenantId(), actor.spaceId(), actor.userId()), mode, startedAt);
            }
            audit(c, request.owner(), "skill.builder." + saved.path("status").asText(), request.key());
            return null;
        });
    }

    @FunctionalInterface
    public interface Transition {
        JsonNode apply(Receipt receipt) throws Exception;
    }

    /** Lock the original encrypted proposal, so competing approve/reject requests cannot both win. */
    public Receipt decide(Request request, String action, Work<Void> authorize, Transition transition)
            throws Exception {
        return db.tx(c -> {
            authorize.run(c);
            Receipt prior = find(c, request, true);
            if (prior == null) throw fail(404, "SKILL_BUILDER_REQUEST_NOT_FOUND");
            JsonNode saved = transition.apply(prior);
            if (saved.equals(prior.envelope())) return prior;
            write(c, request, prior.digest(), saved);
            audit(c, request.owner(), "skill.builder." + action, request.key());
            return new Receipt(prior.digest(), saved);
        });
    }

    private void write(Connection c, Request request, String digest, JsonNode saved) throws Exception {
        if (update(c, """
                UPDATE studio_biz_request_view SET response_json=?
                 WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                """, document(c, json(saved)), request.owner().userId(), request.scope(), request.key(),
                digest) != 1) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
    }
}
