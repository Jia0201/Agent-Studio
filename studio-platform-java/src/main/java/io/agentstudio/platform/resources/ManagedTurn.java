package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;

/** The native service owns the Run. Only the platform receipt can map it to a sandbox grant. */
record ManagedTurn(String runId, String grantId, boolean fileAccess, long expiresAt, JsonNode receipt) {
    record Key(String request, String member) {
        static Key from(JsonNode body) {
            String request = body.path("requestKey").asText("");
            String member = body.path("memberKey").asText("");
            if (!body.path("requestKey").isTextual() || !body.path("memberKey").isTextual()
                    || !request.matches("[A-Za-z0-9_-]{1,64}") || !member.matches("[A-Za-z0-9_-]{1,64}"))
                throw fail(400, "INVALID_MANAGED_TURN");
            return new Key(request, member);
        }
    }

    record Session(String id, String member, String configuration, boolean pythonCompatible) {}

    static boolean runtime(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,128}") && SessionMode.OFF.matches(id, id);
    }

    static Session session(Connection c, SessionMode mode, WorkspacePrincipal owner, String runtime,
            boolean lock) throws Exception {
        return session(c, mode, owner, runtime, lock, false);
    }

    static Session fileSession(Connection c, SessionMode mode, WorkspacePrincipal owner, String runtime,
            boolean lock) throws Exception {
        return session(c, mode, owner, runtime, lock, true);
    }

    private static Session session(Connection c, SessionMode mode, WorkspacePrincipal owner, String runtime,
            boolean lock, boolean staging) throws Exception {
        if (mode != SessionMode.EXECUTION || !runtime(runtime)) throw fail(403, "MANAGED_SESSION_FORBIDDEN");
        // Staging must detect duplicate runtime mappings even if only one has valid origins.
        // Account membership remains a live read in the same statement, outside the locking joins.
        var matches = rows(c, """
                SELECT s.session_id,s.official_session_id,s.official_runtime_session_id,s.engine,
                       m.member_key AS entry_member_key,a.content_digest,
                       p.request_sha256,d.session_id AS managed_session,
                       EXISTS (
                """ + Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?) AS authorized, " + """
                       NOT EXISTS (SELECT 1 FROM studio_agent_binding b WHERE b.tenant_id=a.tenant_id
                           AND b.space_id=a.space_id AND b.agent_id=a.agent_id AND b.revision=a.revision
                           AND b.binding_type IN ('mcpBindings','memoryBindings')) AS python_compatible
                  FROM studio_agent_session_view s
                  LEFT JOIN studio_agent_config a ON a.tenant_id=s.tenant_id AND a.space_id=s.workspace_id
                   AND a.agent_id=s.agent_id AND a.revision=s.configuration_revision AND a.created_by=s.user_id
                  LEFT JOIN studio_agent_member m ON m.tenant_id=a.tenant_id AND m.space_id=a.space_id
                   AND m.agent_id=a.agent_id AND m.revision=a.revision AND m.member_key=a.entry_member_key
                   AND m.is_entry=TRUE
                  LEFT JOIN studio_agent_delivery_view p ON p.tenant_id=s.tenant_id AND p.workspace_id=s.workspace_id
                   AND p.user_id=s.user_id AND p.session_id=s.session_id AND p.request_key='origin:python_debug'
                   AND p.delivery_status='acknowledged'
                  LEFT JOIN studio_agent_delivery_view d ON d.tenant_id=s.tenant_id AND d.workspace_id=s.workspace_id
                   AND d.user_id=s.user_id AND d.session_id=s.session_id AND d.request_key='origin:managed'
                   AND d.delivery_status='acknowledged'
                 WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=? AND s.official_runtime_session_id=?
                """ + (staging ? "" : " AND m.member_key IS NOT NULL AND p.session_id IS NOT NULL AND d.session_id IS NOT NULL")
                + " LIMIT 2" + (lock ? " FOR UPDATE" : ""), owner.userId(), owner.workspaceId(), owner.tenantId(),
                owner.tenantId(), owner.workspaceId(), owner.userId(), runtime);
        if (staging && matches.isEmpty()) throw fail(403, "FILE_SESSION_FORBIDDEN");
        if (staging && matches.size() > 1) throw fail(404, "SESSION_FILE_NOT_FOUND");
        if (matches.size() != 1) throw fail(403, "MANAGED_SESSION_FORBIDDEN");
        var row = matches.get(0);
        String id = text(row, "session_id");
        String engine = text(row, "engine");
        if (!runtime.equals(text(row, "official_runtime_session_id"))
                || !SessionMode.OFF.matches(text(row, "official_session_id"), runtime)
                || !("agentscope-service-java-2.0.5".equals(engine)
                        || "agentscope-service-java-2.0.4".equals(engine))
                || !hash("python-debug/v1/" + id).equals(text(row, "request_sha256"))
                || !id.equals(text(row, "managed_session")) || text(row, "entry_member_key").isBlank()
                || !yes(row, "authorized"))
            throw fail(403, "MANAGED_SESSION_FORBIDDEN");
        return new Session(id, text(row, "entry_member_key"), text(row, "content_digest"),
                yes(row, "python_compatible"));
    }

    static ManagedTurn active(Connection c, WorkspacePrincipal owner, Session session, Key key,
            String grant, boolean lock) throws Exception {
        if (!session.member().equals(key.member())) throw fail(403, "MANAGED_MEMBER_FORBIDDEN");
        var row = one(c, """
                SELECT request_key,receipt_json FROM studio_agent_delivery_view
                 WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                   AND request_key=? AND delivery_status='acknowledged'
                """ + (lock ? " FOR UPDATE" : ""), owner.tenantId(), owner.workspaceId(),
                owner.userId(), session.id(), key.request());
        if (!key.request().equals(text(row, "request_key"))) throw fail(403, "MANAGED_GRANT_FORBIDDEN");
        var turn = parse(session, key.request(), text(row, "receipt_json"));
        if (!turn.grantId.equals(grant) || turn.expiresAt <= System.currentTimeMillis())
            throw fail(403, "MANAGED_GRANT_FORBIDDEN");
        return turn;
    }

    // A completed file remains downloadable by its owner after execution rights expire.
    static String download(Connection c, WorkspacePrincipal owner, Session session, String runId) throws Exception {
        if (runId == null || !runId.matches("[A-Za-z0-9_-]{1,128}")) throw fail(400, "INVALID_IDENTIFIER");
        var links = rows(c, """
                SELECT d.request_key,d.receipt_json FROM studio_agent_delivery_view d
                  JOIN studio_value_node s ON s.parent_id=d.receipt_json AND s.field_name='studio'
                  JOIN studio_value_node n ON n.parent_id=s.id AND n.field_name='nativeTurn'
                  JOIN studio_value_node r ON r.parent_id=n.id AND r.field_name='runId'
                 WHERE d.tenant_id=? AND d.workspace_id=? AND d.user_id=? AND d.session_id=?
                   AND d.delivery_status='acknowledged' AND r.value_type='string' AND r.value_text=?
                 LIMIT 2
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), session.id(), runId);
        if (links.size() != 1) throw fail(404, "SESSION_FILE_NOT_FOUND");
        var row = links.get(0);
        var turn = parse(session, text(row, "request_key"), text(row, "receipt_json"));
        if (!turn.fileAccess || !turn.runId.equals(runId)) throw fail(404, "SESSION_FILE_NOT_FOUND");
        return turn.grantId;
    }

    private static ManagedTurn parse(Session session, String key, String encoded) throws Exception {
        if (encoded.isBlank() || !key.matches("[A-Za-z0-9_-]{1,64}")) throw fail(403, "MANAGED_GRANT_FORBIDDEN");
        var receipt = JSON.readTree(encoded);
        var turn = receipt.at("/studio/nativeTurn");
        String grant = turn.path("grantId").asText("");
        String run = turn.path("runId").asText("");
        if (!turn.path("runId").isTextual() || !run.matches("[A-Za-z0-9_-]{1,128}")
                || receipt.hasNonNull("runId") && !run.equals(receipt.path("runId").textValue())
                || receipt.path("studio").has("requestKey") && !key.equals(receipt.at("/studio/requestKey").textValue())
                || !session.member().equals(turn.path("memberKey").textValue())
                || !turn.path("fileAccess").isBoolean() || !turn.path("expiresAt").isIntegralNumber()
                || !turn.get("expiresAt").canConvertToLong() || turn.get("expiresAt").longValue() <= 0
                || !grant.equals(RequestFields.uuid(grant))) throw fail(403, "MANAGED_GRANT_FORBIDDEN");
        return new ManagedTurn(run, grant, turn.get("fileAccess").booleanValue(),
                turn.get("expiresAt").longValue(), receipt);
    }
}
