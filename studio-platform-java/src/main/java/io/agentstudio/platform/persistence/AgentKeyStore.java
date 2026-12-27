package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import java.sql.Connection;
import java.util.*;

/** Workspace-bound key authorization, mutation receipts and quota revisions. */
public final class AgentKeyStore {
    private AgentKeyStore() {}

    public static boolean ownsApplications(Connection c, AuditActor actor, Set<String> ids) throws Exception {
        var args = new ArrayList<>(List.of(actor.tenantId(), actor.spaceId(), actor.userId()));
        args.addAll(ids);
        var slots = String.join(",", Collections.nCopies(ids.size(), "?"));
        var allowed = rows(c, """
                SELECT agent_id FROM studio_agent_app_view
                WHERE tenant_id=? AND workspace_id=? AND created_by=? AND agent_id IN (%s)
                """.formatted(slots), args.toArray());
        return allowed.size() == ids.size()
                && allowed.stream().allMatch(row -> ids.contains(text(row, "agent_id")));
    }

    public static Map<String, Object> receipt(
            Connection c, AuditActor actor, String scope, String key, boolean lock) throws Exception {
        return one(c, """
                SELECT digest,response_json FROM studio_biz_request_view
                WHERE actor_id=? AND scope_id=? AND request_key=?
                """ + (lock ? " FOR UPDATE" : ""), actor.userId(), scope, key);
    }

    public static void remember(
            Connection c, AuditActor actor, String scope, String key, String digest, String response)
            throws Exception {
        update(c, """
                INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                VALUES (?,?,?,?,?)
                """, actor.userId(), scope, key, digest, document(c, response));
    }

    public static boolean advance(Connection c, AuditActor owner, String id, long expected, int limit)
            throws Exception {
        return update(c, """
                UPDATE studio_res_item_view SET api_key_requests_per_second=?,revision=?
                WHERE id=? AND kind='api-key' AND deleted=FALSE AND tenant_id=? AND space_id=? AND owner_id=? AND revision=?
                """, limit, expected + 1, id, owner.tenantId(), owner.spaceId(), owner.userId(), expected) == 1;
    }

    /** Keep the immutable credential root unchanged so active streams retain their grant. */
    public static boolean advanceRate(Connection c, AuditActor owner, String id, long expected,
            int limit, String version, long now, Map<String, Object> locked) throws Exception {
        if (!advance(c, owner, id, expected, limit)) return false;
        update(c, """
                INSERT INTO studio_res_version_view (id,resource_id,revision,body_json,content_hash,created_at)
                VALUES (?,?,?,?,?,?)
                """, version, id, expected + 1, number(locked, "value_root"), text(locked, "content_hash"), now);
        return true;
    }

    // body_json is the immutable root ID. Project only this version's grant, without hydrating
    // the entire document. Missing membership or application remains distinct from an invalid key.
    private static final String STREAM_GRANT = """
            SELECT v.id AS key_version, r.api_key_requests_per_second,
                   r.tenant_id AS key_tenant_id, r.space_id AS key_space_id,
                   digest.value_text AS key_digest, expiry.value_text AS expires_at,
                   app.value_text AS allowed_application, member_scope.*
              FROM studio_res_item_view r
              JOIN studio_res_version_view v ON v.resource_id=r.id AND v.revision=r.revision
              JOIN studio_value_node revoked ON revoked.parent_id=v.body_json AND revoked.root_id=v.body_json
               AND revoked.field_name='revokedAt' AND revoked.value_type='null'
              JOIN studio_value_node digest ON digest.parent_id=v.body_json AND digest.root_id=v.body_json
               AND digest.field_name='secretHash' AND digest.value_type='string'
              JOIN studio_value_node expiry ON expiry.parent_id=v.body_json AND expiry.root_id=v.body_json
               AND expiry.field_name='expiresAt' AND (expiry.value_type='null'
                    OR (expiry.value_type='string' AND expiry.value_text IS NOT NULL))
              LEFT JOIN studio_value_node apps ON apps.parent_id=v.body_json AND apps.root_id=v.body_json
               AND apps.field_name='applicationIds' AND apps.value_type='array'
              LEFT JOIN studio_value_node app ON app.parent_id=apps.id AND app.root_id=v.body_json
               AND app.value_type='string' AND app.value_text=?
              LEFT JOIN (%s AND s.id=?) member_scope
                ON member_scope.user_id=r.owner_id AND member_scope.space_id=r.space_id
               AND member_scope.tenant_id=r.tenant_id
             WHERE r.id=? AND r.kind='api-key' AND r.deleted=FALSE
            """.formatted(WorkspaceQueries.CONTEXT);

    public static Map<String, Object> grant(Connection c, String application, String space, String id)
            throws Exception {
        return one(c, STREAM_GRANT, application, space, id);
    }

    public static Map<String, Object> current(
            Connection c, AuditActor scope, String keyId, String versionId) throws Exception {
        return one(c, """
                SELECT EXISTS (
                """ + WorkspaceQueries.CONTEXT + """
                   AND u.id=r.owner_id AND s.id=r.space_id AND t.id=r.tenant_id
                ) AS active_member
                  FROM studio_res_item_view r JOIN studio_res_version_view v
                    ON v.resource_id=r.id AND v.revision=r.revision
                  JOIN studio_res_version_view issued
                    ON issued.resource_id=r.id AND issued.body_json=v.body_json
                 WHERE r.id=? AND r.kind='api-key' AND r.deleted=FALSE AND issued.id=?
                   AND r.tenant_id=? AND r.space_id=? AND r.owner_id=?
                """, keyId, versionId, scope.tenantId(), scope.spaceId(), scope.userId());
    }
}
