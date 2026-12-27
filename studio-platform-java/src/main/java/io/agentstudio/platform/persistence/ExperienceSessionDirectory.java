package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.context.WorkspacePrincipal;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Current bindings have a single row. Existing versioned sessions stay readable in place. */
public record ExperienceSessionDirectory(WorkspacePrincipal consumer, String experienceId, String kind) {
    private static final String SCOPE =
            " tenant_id=? AND space_id=? AND consumer_id=? AND experience_id=? AND identity_kind=?";

    private static final String LEGACY = """
             FROM studio_res_item_view r JOIN studio_res_version_view v
               ON v.resource_id=r.id AND v.revision=r.revision
            WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=?
              AND r.kind='experience-session' AND r.deleted=FALSE
              AND JSON_VALUE(v.body_json,'$.experienceId')=?
            """;

    private static final String DIRECTORY = """
            SELECT binding_id AS id,created_at,session_id,publication_no,NULL AS body_json,NULL AS content_hash
              FROM studio_experience_binding WHERE
            """ + SCOPE + """
             AND session_id IS NOT NULL
            UNION ALL
            SELECT r.id,r.created_at,NULL AS session_id,NULL AS publication_no,v.body_json,v.content_hash
            """ + LEGACY + " AND JSON_VALUE(v.body_json,'$.sessionId') IS NOT NULL";

    private List<String> arguments() {
        return List.of(consumer.tenantId(), consumer.workspaceId(), consumer.userId(), experienceId, kind,
                consumer.tenantId(), consumer.workspaceId(), consumer.userId(), experienceId);
    }

    public long total(Connection c) throws Exception {
        var count = one(c, "SELECT COUNT(*) AS total FROM (" + DIRECTORY + ") sessions", arguments().toArray());
        return number(count, "total");
    }

    public List<Map<String, Object>> page(Connection c, long offset, int size) throws Exception {
        return PlatformOrm.page(c, DIRECTORY + " ORDER BY created_at DESC,id", arguments(), offset, size);
    }

    public Map<String, Object> find(Connection c, String id, boolean first) throws Exception {
        return one(c, "SELECT * FROM studio_experience_binding WHERE " + SCOPE
                        + (first ? " AND binding_id=?" : " AND session_id=?"),
                consumer.tenantId(), consumer.workspaceId(), consumer.userId(), experienceId, kind, id);
    }

    public Map<String, Object> legacy(Connection c, String id, boolean first) throws Exception {
        return one(c, "SELECT r.id,v.body_json,v.content_hash" + LEGACY
                        + (first ? " AND r.id=?" : " AND JSON_VALUE(v.body_json,'$.sessionId')=?"),
                consumer.tenantId(), consumer.workspaceId(), consumer.userId(), experienceId, id);
    }

    /** Read the original binding and the minimum dispatch policy in a single indexed lookup. */
    public Map<String, Object> turn(Connection c, WorkspacePrincipal owner, JsonNode current,
            String key, boolean first) throws Exception {
        String match = first ? "binding_id" : "session_id";
        String legacy = first ? """
                EXISTS (SELECT 1 FROM studio_res_item_view WHERE id=? AND kind='experience-session')
                OR EXISTS (SELECT 1 FROM studio_agent_session WHERE tenant_id=? AND space_id=?
                      AND user_id=? AND session_id=? AND official_session_id IS NULL)
                """ : "FALSE";
        String guest = "guest".equals(kind) ? """
                EXISTS (SELECT 1 FROM studio_value_node k JOIN studio_value_node v
                          ON v.root_id=k.root_id AND v.parent_id=k.id
                         WHERE k.root_id=c.definition_root_id AND k.field_name='knowledgeBindings')
                """ : "FALSE";
        var args = new ArrayList<Object>();
        if (first) Collections.addAll(args, key, consumer.tenantId(), consumer.workspaceId(), consumer.userId(),
                "creating_" + key);
        Collections.addAll(args, consumer.tenantId(), consumer.workspaceId(), consumer.userId(), experienceId,
                kind, key, owner.tenantId(), owner.workspaceId(), owner.userId(), current.get("applicationId").asText(),
                current.get("configurationRevision").asLong());
        return one(c, """
                SELECT b.*, (%s) AS prior_attempt, (%s) AS member_only,
                       c.agent_name,c.content_digest AS fixed_digest,
                       EXISTS (SELECT 1 FROM studio_value_node n WHERE n.root_id=c.definition_root_id
                         AND n.parent_id=n.root_id AND n.field_name='sandbox' AND n.value_type='object') AS scripted
                  FROM (SELECT 1 AS seed) seed
                  LEFT JOIN studio_experience_binding b ON %s AND b.%s=?
                  LEFT JOIN studio_agent_config c ON c.tenant_id=? AND c.space_id=? AND c.created_by=?
                   AND c.agent_id=COALESCE(b.agent_id,?) AND c.revision=COALESCE(b.config_revision,?)
                """.formatted(legacy, guest, SCOPE, match), args.toArray());
    }

    /** A creation key protects only the gateway call. Completed rows use the gateway session ID. */
    public record First(ExperienceSessionDirectory directory, String id, String digest, boolean pending,
            JsonNode pin, WorkspacePrincipal owner, String login, long expiresAt, long idle) {
        @Override public String toString() { return "ExperienceFirst[redacted]"; }

        public void save(Connection c, WorkspacePrincipal principal, String session,
                String agent, String chat, String engine, String createdAt) throws Exception {
            if (!directory.consumer.equals(principal)) throw fail(403, "EXPERIENCE_SCOPE_CHANGED");
            update(c, """
                    INSERT INTO studio_agent_session_view
                     (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,engine,created_at,
                      official_session_id,official_agent_id,official_chat_id,official_runtime_session_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    """, principal.tenantId(), principal.workspaceId(), principal.userId(), session,
                    pin.get("applicationId").asText(), pin.get("configurationRevision").asLong(), engine,
                    createdAt, session, agent, chat, session);
            bind(c, session);
        }

        /** Insert only a complete binding. An old interrupted creation may already have a pending row. */
        public void bind(Connection c, String session) throws Exception {
            long now = System.currentTimeMillis();
            if (expiresAt <= now) throw fail(401, "EXPERIENCE_CREDENTIAL_EXPIRED");
            boolean preview = "preview".equals(directory.kind);
            var principal = directory.consumer;
            var args = new ArrayList<Object>();
            String write;
            if (pending) {
                write = "UPDATE studio_experience_binding SET session_id=? WHERE " + SCOPE
                        + " AND binding_id=? AND first_hash=? AND session_id IS NULL AND ";
                Collections.addAll(args, session, principal.tenantId(), principal.workspaceId(),
                        principal.userId(), directory.experienceId, directory.kind, id, digest);
            } else {
                write = """
                        INSERT INTO studio_experience_binding
                         (id,binding_id,tenant_id,space_id,consumer_id,identity_kind,experience_id,first_hash,session_id,
                          created_at,publication_no,home_id,home_version_id,deployment_id,agent_id,release_id,
                          config_revision,config_hash,engine)
                        SELECT ?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,? FROM DUAL WHERE
                        """;
                Collections.addAll(args, StudioIds.next(), id, principal.tenantId(), principal.workspaceId(),
                        principal.userId(), directory.kind, directory.experienceId, digest, session, now,
                        pin.get("version").asLong(), pin.get("homeId").asText(), pin.get("homeVersionId").asText(),
                        pin.at("/presentation/deploymentId").asText(), pin.get("applicationId").asText(),
                        pin.get("releaseId").asText(), pin.get("configurationRevision").asLong(),
                        pin.get("configurationSha256").asText(), pin.path("engine").textValue());
            }
            if (preview) args.add(login);
            Collections.addAll(args, owner.userId(), owner.workspaceId(), owner.tenantId(), directory.experienceId);
            if (preview) Collections.addAll(args, now, now - idle);
            String guard = preview ? ExperiencePreviews.LIVE_OWNER : ExperiencePreviews.LIVE_PUBLISHER;
            try (var st = statement(c, write + "EXISTS (" + guard + ")", args.toArray())) {
                if (st.executeUpdate() != 1) throw preview ? fail(401, "EXPERIENCE_PREVIEW_LOGIN_EXPIRED")
                        : fail(403, "EXPERIENCE_OWNER_UNAVAILABLE");
            }
        }
    }

    public Map<String, Object> home(Connection c, WorkspacePrincipal owner, Map<String, Object> pin)
            throws Exception {
        var row = one(c, """
                SELECT v.revision AS home_revision,v.body_json AS home_json,v.content_hash
                  FROM studio_res_item_view h JOIN studio_res_version_view v ON v.resource_id=h.id
                 WHERE h.tenant_id=? AND h.space_id=? AND h.owner_id=? AND h.kind='mobile-home'
                   AND h.id=? AND v.id=?
                """, consumer.tenantId(), consumer.workspaceId(), owner.userId(),
                text(pin, "home_id"), text(pin, "home_version_id"));
        if (row == null) throw fail(409, "HOME_PUBLICATION_MISMATCH");
        return row;
    }
}
