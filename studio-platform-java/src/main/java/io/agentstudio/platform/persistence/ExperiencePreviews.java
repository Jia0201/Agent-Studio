package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.context.WorkspacePrincipal;

import java.sql.Connection;
import java.util.Map;

/** Login-bound preview access. Keep references to the published home and deployment only. */
public final class ExperiencePreviews {
    private ExperiencePreviews() {}

    // Resolve the credential / experience by unique key before checking each membership.
    // Every leg is required by ACTIVE, including when a membership row has disappeared.
    private static final String MEMBER = """
             LEFT JOIN studio_iam_user_view u ON u.id=e.owner_id AND u.disabled=FALSE
             LEFT JOIN studio_org_space_view s ON s.id=e.space_id AND s.tenant_id=e.tenant_id AND s.enabled=TRUE
             LEFT JOIN studio_org_tenant_view t ON t.id=e.tenant_id AND t.enabled=TRUE
             LEFT JOIN studio_org_space_member_view sm ON sm.space_id=e.space_id AND sm.user_id=e.owner_id
              AND sm.enabled=TRUE
             LEFT JOIN studio_org_tenant_member_view tm ON tm.tenant_id=e.tenant_id AND tm.user_id=e.owner_id
              AND tm.enabled=TRUE
            """;
    private static final String ACTIVE_MEMBER = """
              AND e.kind='experience' AND e.deleted=FALSE
              AND u.id IS NOT NULL AND s.id IS NOT NULL AND t.id IS NOT NULL
              AND sm.user_id IS NOT NULL AND tm.user_id IS NOT NULL
            """;

    private static final String ACTIVE = ACTIVE_MEMBER
            + " AND ls.revoked=FALSE AND ls.expires_at>? AND ls.last_seen>?";

    static final String LIVE_PUBLISHER = "SELECT 1 FROM studio_res_item_view e " + MEMBER + """
             WHERE e.owner_id=? AND e.space_id=? AND e.tenant_id=? AND e.id=?
            """ + ACTIVE_MEMBER;

    static final String LIVE_OWNER = """
            SELECT 1 FROM studio_res_item_view e
              JOIN studio_auth_session_view ls ON ls.space_id=e.space_id AND ls.user_id=e.owner_id
            """ + MEMBER + """
             WHERE ls.token_hash=? AND e.owner_id=? AND e.space_id=? AND e.tenant_id=? AND e.id=?
            """ + ACTIVE;

    // Read the published references with the owned draft. Agent content is only needed at execution.
    private static final String PREVIEW = """
            SELECT e.revision,app.home_id,app.application_id AS agent_id,
                   prior.id AS prior_id,
                   pin.pinned_version_id AS home_version_id,pin.pinned_revision,
                   v.revision AS home_revision,v.body_json AS home_root,v.content_hash,
                   fixed.version_id AS fixed_version,fixed.application_id AS fixed_agent,
                   d.id AS deployment_id,p.id AS release_id,p.configuration_revision AS config_revision,
                   p.configuration_hash AS config_hash,
                   (SELECT n.value_text FROM studio_value_node n WHERE n.root_id=p.load_receipt_json
                     AND n.parent_id=n.root_id AND n.field_name='engine' AND n.value_type='string') AS engine
              FROM studio_res_item_view e
              JOIN studio_auth_session_view ls ON ls.space_id=e.space_id AND ls.user_id=e.owner_id
            """ + MEMBER + """
              JOIN studio_res_version_view ev ON ev.resource_id=e.id AND ev.revision=e.revision
              JOIN studio_experience_app app ON app.version_id=ev.id
              LEFT JOIN studio_experience_preview_access prior ON prior.retry_hash=? AND prior.experience_id=e.id
               AND prior.tenant_id=e.tenant_id AND prior.space_id=e.space_id AND prior.owner_id=e.owner_id
              LEFT JOIN studio_res_item_view h ON h.id=app.home_id AND h.tenant_id=e.tenant_id
               AND h.space_id=e.space_id AND h.owner_id=e.owner_id AND h.kind='mobile-home' AND h.deleted=FALSE
              LEFT JOIN (studio_home_publication pin JOIN studio_res_version_view pv ON pv.id=pin.version_id
                         JOIN studio_res_item_view ptr ON ptr.id=pv.resource_id AND ptr.revision=pv.revision)
                ON ptr.tenant_id=h.tenant_id AND ptr.space_id=h.space_id AND ptr.owner_id=h.owner_id
               AND ptr.kind='mobile-publication' AND ptr.deleted=FALSE AND pin.home_id=h.id
              LEFT JOIN studio_res_version_view v ON v.resource_id=h.id AND v.id=pin.pinned_version_id
              LEFT JOIN studio_mobile_home fixed ON fixed.version_id=v.id
              LEFT JOIN studio_agent_deployment_view d ON d.tenant_id=e.tenant_id AND d.space_id=e.space_id
               AND d.user_id=e.owner_id AND d.agent_id=app.application_id
              LEFT JOIN studio_agent_release_view p ON p.id=d.release_id AND p.tenant_id=d.tenant_id
               AND p.space_id=d.space_id AND p.user_id=d.user_id AND p.agent_id=d.agent_id
             WHERE ls.token_hash=? AND e.owner_id=? AND e.space_id=? AND e.tenant_id=? AND e.id=?
            """ + ACTIVE;

    public static Map<String, Object> preview(Connection c, WorkspacePrincipal owner, String login,
            String id, String retry, long now, long idle) throws Exception {
        var rows = rows(c, PREVIEW, retry, login, owner.userId(),
                owner.workspaceId(), owner.tenantId(), id, now, now - idle);
        if (rows.isEmpty()) throw fail(401, "EXPERIENCE_PREVIEW_LOGIN_EXPIRED");
        if (rows.size() != 1) throw fail(409, "HOME_PUBLICATION_MISMATCH");
        return rows.get(0);
    }

    public record Access(String experienceId, String loginHash, String retryHash,
            String requestHash, String origin, String accessHash, String ciphertext, long until) {
        @Override
        public String toString() {
            return "PreviewAccess[redacted]";
        }
    }

    public static void insert(Connection c, WorkspacePrincipal owner, Access access,
            Map<String, Object> pin) throws Exception {
        update(c, """
                INSERT INTO studio_experience_preview_access
                (tenant_id,space_id,owner_id,experience_id,draft_revision,login_hash,retry_hash,
                 request_hash,origin,access_hash,access_ciphertext,access_until,
                 home_id,home_version_id,deployment_id,agent_id,release_id,config_revision,config_hash,engine)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), access.experienceId(),
                number(pin, "revision"), access.loginHash(), access.retryHash(), access.requestHash(),
                access.origin(), access.accessHash(), access.ciphertext(), access.until(),
                text(pin, "home_id"), text(pin, "home_version_id"), text(pin, "deployment_id"),
                text(pin, "agent_id"), text(pin, "release_id"), number(pin, "config_revision"),
                text(pin, "config_hash"), pin.get("engine"));
    }

    private static final String AUTH = """
            ,p.login_hash,p.experience_id,p.draft_revision,p.origin,
             p.access_until,p.is_revoked,p.home_id,p.home_version_id,
             p.deployment_id,p.agent_id,p.release_id,p.config_revision,p.config_hash,p.engine,
             v.revision AS home_revision,v.body_json AS home_root,v.content_hash
              FROM studio_experience_preview_access p
              JOIN studio_res_item_view e ON e.id=p.experience_id AND e.tenant_id=p.tenant_id
               AND e.space_id=p.space_id AND e.owner_id=p.owner_id
              JOIN studio_auth_session_view ls ON ls.token_hash=p.login_hash
               AND ls.space_id=p.space_id AND ls.user_id=p.owner_id
              JOIN studio_res_version_view v ON v.id=p.home_version_id AND v.resource_id=p.home_id
            """ + MEMBER + " WHERE ";

    public static Map<String, Object> authorized(Connection c, String digest, long now, long idle)
            throws Exception {
        return one(c, "SELECT " + WorkspaceQueries.MEMBER_COLUMNS + AUTH + "p.access_hash=?" + ACTIVE,
                digest, now, now - idle);
    }

    public static Map<String, Object> retry(Connection c, WorkspacePrincipal owner, String id,
            String retry, long now, long idle) throws Exception {
        return one(c, "SELECT p.request_hash,p.access_ciphertext,e.revision" + AUTH +
                "p.retry_hash=? AND p.tenant_id=? AND p.space_id=? AND p.owner_id=? AND p.experience_id=?" + ACTIVE,
                retry, owner.tenantId(), owner.workspaceId(), owner.userId(), id, now, now - idle);
    }
}
