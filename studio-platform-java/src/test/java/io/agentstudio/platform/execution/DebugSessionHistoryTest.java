package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real cookie routes, synthetic H2 rows, no model or remote observation service. */
class DebugSessionHistoryTest {
    private final DebugProjectionApiTest f = new DebugProjectionApiTest();
    private String path;
    private Jdbc db;

    @BeforeEach
    void setUp(@TempDir Path pins) throws Exception {
        f.pins = pins;
        f.setup();
        db = f.fixture.db;
        path = "/api/agent-applications/" + f.app + "/sessions";
    }

    @AfterEach
    void close() throws Exception {
        f.close();
    }

    private JsonNode get(String suffix) throws Exception {
        return f.response(200, f.send(f.manager, "GET", path + suffix, null));
    }

    private JsonNode delete(String id, int status) throws Exception {
        return f.response(status, f.send(f.manager, "DELETE", path + "/" + id, null));
    }

    private void mark(String id, String key, String status) throws Exception {
        var actor = f.fixture.actor;
        db.tx(c -> update(c, """
                INSERT INTO studio_agent_delivery_view
                  (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                 VALUES (?,?,?,?,?,?,?,NULL)
                """, actor.tenantId(), actor.spaceId(), actor.userId(), id, key, ConfigurationStore.hash(key), status));
    }

    private void own(String id) throws Exception {
        mark(id, "origin:python_debug", "acknowledged");
        mark(id, "first", "acknowledged");
    }

    @Test
    void scopedPagesUseLastRootRunAndCanReopenOlderSessions() throws Exception {
        mark(f.session, "origin:debug", "acknowledged");
        mark(f.session, "first", "acknowledged");
        mark(f.session, "second", "acknowledged");
        for (int i = 0; i < 11; i++) {
            String id = UUID.randomUUID().toString();
            f.addSession(id);
            own(id);
            mark(id, "second", "acknowledged");
        }
        db.tx(c -> update(c, "UPDATE studio_agent_session_view SET created_at=? WHERE session_id=?",
                "2026-01-01T00:00:00Z", f.session));
        f.started();
        f.add("user.message", Map.of("text", "业务\n 分析"));
        f.add("session.status_idle", Map.of());
        var second = UUID.randomUUID().toString();
        f.add("session.run_started", Map.of("run_id", second));
        f.add("user.message", Map.of("text", "second turn"));
        f.add("session.status_idle", Map.of());
        var page = get("?page=2&pageSize=10");
        assertEquals(12, page.path("total").asInt());
        assertEquals(2, page.path("items").size());
        assertEquals(2, f.runtimeReads.get());
        var last = page.at("/items/1");
        assertEquals(f.session, last.path("sessionId").asText());
        assertEquals("业务 分析", last.path("title").asText());
        assertEquals(second, last.path("lastRunId").asText());
        assertEquals(OfficialRunExport.traceId(f.fixture.actor.principal(), f.session, second), last.path("traceId").asText());
        assertTrue(last.path("canDelete").asBoolean());
        assertFalse(last.has("deleteBlockedReason"));
        var runs = f.response(200, f.send(f.manager, "GET", "/api/agent-applications/" + f.app
                + "/runs?sessionId=" + f.session, null));
        assertEquals(last.path("traceId"), runs.at("/items/1/traceId"));
        assertTrue(get("?page=3").path("items").isEmpty());
        String workspaceHistory = "/api/agent-debug/sessions?page=2&pageSize=10";
        f.response(401, f.send(f.anonymous, "GET", workspaceHistory, null));
        var global = f.response(200, f.send(f.manager, "GET", workspaceHistory, null));
        assertEquals(12, global.path("total").asInt());
        assertEquals(f.app, global.at("/items/1/agentId").asText());
        assertEquals(last.path("traceId"), global.at("/items/1/traceId"));
        f.response(400, f.send(f.manager, "GET", path + "?page=0", null));
        f.response(400, f.send(f.manager, "GET", path + "?pageSize=21", null));
    }

    @Test
    void foreignOwnerWorkspaceAndChannelAreNeverReadOrDeleted() throws Exception {
        f.response(401, f.send(f.anonymous, "GET", path, null));
        mark(f.session, "origin:managed", "acknowledged");
        mark(f.session, "published", "acknowledged");
        delete(f.session, 404);
        for (String field : new String[] {"tenant_id", "workspace_id", "user_id", "agent_id"}) {
            String id = UUID.randomUUID().toString();
            f.addSession(id);
            own(id);
            db.tx(c -> {
                update(c, "UPDATE studio_agent_session_view SET " + field + "='other' WHERE session_id=?", id);
                if (!field.equals("agent_id"))
                    update(c, "UPDATE studio_agent_delivery_view SET " + field + "='other' WHERE session_id=?", id);
                return null;
            });
            delete(id, 404);
        }
        assertEquals(0, get("").path("total").asInt());
        assertEquals(0, f.runtimeReads.get());
    }

    @Test
    void deletingRechecksUnknownPendingAndActiveRuns() throws Exception {
        own(f.session);
        var row = get("").at("/items/0");
        assertTrue(row.path("traceId").isNull());
        assertTrue(row.path("lastRunId").isNull());
        assertEquals("SESSION_STATE_UNKNOWN", row.path("deleteBlockedReason").asText());
        assertEquals("SESSION_STATE_UNKNOWN", delete(f.session, 409).path("error").asText());
        f.started();
        assertEquals("SESSION_ACTIVE", get("").at("/items/0/deleteBlockedReason").asText());
        assertEquals("SESSION_ACTIVE", delete(f.session, 409).path("error").asText());
        f.add("session.status_idle", Map.of());
        assertTrue(get("").at("/items/0/canDelete").asBoolean());
        mark(f.session, "next", "dispatching");
        assertEquals("SESSION_STATE_UNKNOWN", delete(f.session, 409).path("error").asText());
        db.tx(c -> update(c, "UPDATE studio_agent_delivery_view SET delivery_status='acknowledged' WHERE request_key='next'"));
        assertFalse(get("").at("/items/0/canDelete").asBoolean());
        assertEquals("SESSION_STATE_UNKNOWN", delete(f.session, 409).path("error").asText());
    }

    @Test
    void softDeleteRetainsEvidenceButDisallowsHistoryLookupAndLateDispatch() throws Exception {
        own(f.session);
        f.started();
        f.add("session.status_idle", Map.of());
        var deleted = delete(f.session, 200);
        assertEquals(f.session, deleted.path("sessionId").asText());
        assertTrue(deleted.path("deleted").asBoolean());
        int reads = f.runtimeReads.get();
        assertEquals(0, get("").path("total").asInt());
        assertTrue(f.projection.list(f.fixture.actor, f.app, null).isEmpty());
        f.response(404, f.send(f.manager, "GET", "/api/agent-applications/" + f.app
                + "/runs?sessionId=" + f.session, null));
        f.response(404, f.send(f.manager, "GET", "/api/agent-sessions/" + f.session + "/runs", null));
        delete(f.session, 404);
        db.read(c -> {
            assertNotNull(one(c, "SELECT session_id FROM studio_agent_session_view WHERE session_id=?", f.session));
            assertNotNull(one(c, "SELECT session_id FROM studio_agent_delivery_view WHERE session_id=?"
                    + " AND request_key='first' AND delivery_status='acknowledged'", f.session));
            assertNotNull(one(c, "SELECT id FROM studio_iam_audit_view WHERE action='agent.session.delete' AND target_id=?", f.session));
            assertFalse(DebugSessionHistory.isDebug(c, f.fixture.actor.principal(), f.session));
            assertThrows(ConfigurationStore.Failure.class,
                    () -> DebugSessionHistory.lockVisible(c, f.fixture.actor.principal(), f.session));
            return null;
        });
        assertEquals(reads, f.runtimeReads.get());
    }
}
