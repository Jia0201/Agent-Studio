package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Cookie-authenticated platform, isolated H2 and a counted local runtime. */
class EventReadSnapshotTest {
    private final DebugProjectionApiTest f = new DebugProjectionApiTest();
    private String runPath, attemptPath;

    @BeforeEach
    void setup(@TempDir Path pins) throws Exception {
        f.pins = pins;
        f.setup();
        runPath = "/api/agent-runs/" + f.run + "/events";
        attemptPath = "/api/agent-attempts/" + f.attempt + "/events";
        f.started();
    }

    @AfterEach
    void close() throws Exception {
        f.close();
    }

    private JsonNode get(String path, int status, int expectedReads) throws Exception {
        int before = f.runtimeReads.get();
        var response = f.response(status, f.send(f.manager, "GET", path, null));
        assertEquals(expectedReads, f.runtimeReads.get() - before);
        return response;
    }

    @Test
    void allLocatorsReadOneSnapshotAndRetainFullSessionCursor() throws Exception {
        f.add("agent.message", Map.of("text", "first"));
        f.add("session.status_idle", Map.of());
        f.add("session.run_started", Map.of("run_id", UUID.randomUUID().toString()));
        f.add("agent.message", Map.of("text", "second"));
        get(runPath, 404, 0);
        get(attemptPath, 404, 0);
        var scoped = get(runPath + "?sessionId=" + f.session, 200, 1);
        assertEquals("first", scoped.at("/run/result/text").asText());
        assertEquals("5", scoped.path("nextCursor").asText());
        assertFalse(scoped.toString().contains("second"));
        for (var path : List.of(runPath, runPath + "?attemptId=" + f.attempt,
                runPath + "?sessionId=" + f.session + "&attemptId=" + f.attempt,
                attemptPath, attemptPath + "?sessionId=" + f.session))
            assertEquals(scoped, get(path, 200, 1));
        assertTrue(get(runPath + "?after=5", 200, 1).path("items").isEmpty());
        get(runPath + "?attemptId=" + UUID.randomUUID(), 404, 1);
        get(runPath + "?attemptId=invalid", 400, 0);
    }

    @Test
    void recoveredLocatorStillChecksEvidenceOwnershipAndDeletion() throws Exception {
        var owner = f.fixture.actor;
        get(runPath + "?sessionId=" + f.session, 200, 1);
        var restored = new LegacyExecutionProjection(f.fixture.db, f.fixture.store, f.projection.execution);
        assertEquals(f.run, node(restored.workbenchEvents(owner, null, f.run, "0")).at("/run/id").asText());
        int reads = f.runtimeReads.get();
        var other = new Accounts.Actor(UUID.randomUUID().toString(), owner.spaceId(), owner.tenantId(),
                "admin", "admin", true, "", "Other", "", "Space");
        assertEquals(404, assertThrows(ConfigurationStore.Failure.class,
                () -> restored.workbenchEvents(other, null, f.run, "0")).status);
        assertEquals(404, assertThrows(ConfigurationStore.Failure.class,
                () -> restored.workbenchEvents(other, f.session, f.run, "0")).status);
        assertEquals(reads, f.runtimeReads.get());
        ((com.fasterxml.jackson.databind.node.ObjectNode) f.raw.get(0)).put("id", UUID.randomUUID().toString());
        assertEquals("RUN_LOCATOR_EVIDENCE_MISMATCH", get(runPath, 409, 1).path("error").asText());
        f.fixture.db.tx(c -> update(c, """
                INSERT INTO studio_agent_delivery_view
                  (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status)
                VALUES (?,?,?,?,?,?,?)
                """, owner.tenantId(), owner.spaceId(), owner.userId(), f.session, "origin:debug",
                ConfigurationStore.hash("origin:debug"), "deleted"));
        get(runPath, 404, 0);
        get(attemptPath, 404, 0);
        get(runPath + "?sessionId=" + f.session, 404, 0);
    }

    @Test
    void explicitAttemptDoesNotAddASecondRoundOfDatabaseReads() throws Exception {
        var owner = f.fixture.actor;
        f.projection.sessionRuns(owner, f.session);
        int statements;
        try (var timing = JdbcTiming.begin()) {
            f.projection.workbenchEvents(owner, f.session, f.run, "0");
            statements = timing.statements();
            assertTrue(statements > 0);
        }
        try (var timing = JdbcTiming.begin()) {
            f.projection.workbenchEvents(owner, f.session, f.run, f.attempt, "0");
            assertEquals(statements, timing.statements());
        }
        f.add("session.run_started", Map.of("run_id", UUID.randomUUID().toString(), "attempt_id", f.attempt));
        get(attemptPath + "?sessionId=" + f.session, 409, 1);
        f.started();
        get(runPath + "?sessionId=" + f.session, 409, 1);
    }
}
