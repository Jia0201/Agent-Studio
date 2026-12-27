package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.StudioIds;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Set;

/** One server-only delivery marker per external session. No generic resource version or copied response. */
final class ExternalSessionBindings {
    private ExternalSessionBindings() {}

    private static String marker(ExternalAgentApi.Access access) {
        // Client turn keys cannot contain a colon. Store only the key ID, never the API secret.
        return "origin:external:" + access.keyId();
    }

    static void bind(Jdbc db, ExternalAgentApi.Access access, String app, String requestKey,
            String session, JsonNode input, boolean created) throws Exception {
        var actor = access.actor();
        String digest = ConfigurationStore.hash(json(input));
        if (!created && db.read(c -> alreadyBound(c, access, session, requestKey, digest))) return;
        try {
            db.tx(c -> {
                // Recheck active membership and ownership in the same statement as the write.
                // The insert-select binds the row ID explicitly (Jdbc.update handles VALUES only).
                try (var insert = statement(c, """
                        INSERT INTO studio_agent_delivery_view
                            (studio_row_id,tenant_id,workspace_id,user_id,session_id,request_key,
                             request_sha256,delivery_status,receipt_json)
                        SELECT ?,s_owner.tenant_id,s_owner.workspace_id,s_owner.user_id,s_owner.session_id,?,?,'acknowledged',NULL
                          FROM studio_agent_session_view s_owner
                         WHERE s_owner.tenant_id=? AND s_owner.workspace_id=? AND s_owner.user_id=?
                           AND s_owner.session_id=? AND s_owner.agent_id=?
                           AND EXISTS (
                        """ + Accounts.CONTEXT + " AND u.id=s_owner.user_id AND t.id=s_owner.tenant_id AND s.id=s_owner.workspace_id)",
                        StudioIds.next(), marker(access), digest, actor.tenantId(), actor.spaceId(),
                        actor.userId(), session, app)) {
                    if (insert.executeUpdate() != 1) throw fail(403, "WORKSPACE_FORBIDDEN");
                }
                audit(c, actor, "external-session.saved", session);
                return null;
            });
        } catch (SQLException collision) {
            if (!Set.of("23000", "23505").contains(collision.getSQLState())
                    || !db.read(c -> alreadyBound(c, access, session, requestKey, digest))) throw collision;
        }
    }

    private static boolean alreadyBound(Connection c, ExternalAgentApi.Access access, String session,
            String requestKey, String digest) throws Exception {
        var actor = access.actor();
        var row = one(c, """
                SELECT request_sha256 AS digest FROM studio_agent_delivery_view
                 WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                   AND request_key=? AND delivery_status='acknowledged'
                """, actor.tenantId(), actor.spaceId(), actor.userId(), session, marker(access));
        // Older requests kept their original input digest in the generic request ledger.
        if (row == null) {
            String scope = ConfigurationStore.hash("external-session:" + actor.tenantId()
                    + ":" + actor.spaceId() + ":" + access.keyId());
            row = one(c, """
                    SELECT digest FROM studio_biz_request_view
                     WHERE actor_id=? AND scope_id=? AND request_key=?
                    """, actor.userId(), scope, requestKey);
        }
        if (row == null) return false;
        if (!digest.equals(text(row, "digest"))) throw fail(409, "IDEMPOTENCY_CONFLICT");
        return true;
    }

    static void require(Jdbc db, ExternalAgentApi.Access access, String app, String session) throws Exception {
        var actor = access.actor();
        boolean owned = db.read(c -> {
            var row = one(c, """
                    SELECT 1 AS owned FROM studio_agent_delivery_view d
                      JOIN studio_agent_session_view s ON s.tenant_id=d.tenant_id AND s.workspace_id=d.workspace_id
                       AND s.user_id=d.user_id AND s.session_id=d.session_id
                     WHERE d.tenant_id=? AND d.workspace_id=? AND d.user_id=? AND d.session_id=?
                       AND d.request_key=? AND d.delivery_status='acknowledged' AND s.agent_id=?
                    """, actor.tenantId(), actor.spaceId(), actor.userId(), session, marker(access), app);
            if (row != null) return true;
            // Read pre-migration bindings without writing a second copy.
            return one(c, """
                    SELECT r.id FROM studio_res_item_view r JOIN studio_res_version_view v
                    ON v.resource_id=r.id AND v.revision=r.revision
                    WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=?
                      AND r.kind='external-session' AND r.deleted=FALSE
                      AND JSON_VALUE(v.body_json,'$.keyId')=?
                      AND JSON_VALUE(v.body_json,'$.applicationId')=?
                      AND JSON_VALUE(v.body_json,'$.sessionId')=?
                    """, actor.tenantId(), actor.spaceId(), actor.userId(), access.keyId(), app, session) != null;
        });
        if (!owned) throw fail(404, "SESSION_NOT_FOUND");
    }
}
