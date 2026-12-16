package io.agentstudio.platform.channels;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

class SessionProvisioningBoundaryTest {
    @TempDir Path temp;
    PublishedExecutionTest f;

    @BeforeEach
    void start() throws Exception {
        f = new PublishedExecutionTest();
        f.pins = temp;
        f.setup();
    }

    @AfterEach
    void close() {
        if (f != null) f.stop();
    }

    long links() throws Exception {
        return f.db.read(
                c ->
                        Jdbc.number(
                                Jdbc.one(c, "SELECT COUNT(*) AS n FROM studio_agent_session_view"),
                                "n"));
    }

    @Test
    void registrationFailureDoesNotCreateAnUnknownChatClaim() throws Exception {
        f.failRegistration = true;
        assertEquals(
                "OFFICIAL_SERVICE_HTTP_503",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        f.execution.createSession(
                                                f.actor.principal(), f.app, 1, "same-session-key"))
                        .getMessage());
        assertEquals(0, links());
        assertEquals(0, f.events.size());
        assertEquals(0, f.turns.get());
        f.failRegistration = false;
        var created = f.execution.createSession(f.actor.principal(), f.app, 1, "same-session-key");
        assertFalse(created.path("officialSessionId").asText().isBlank());
        assertEquals(1, links());
        assertEquals(1, f.events.size());
        assertEquals(
                created,
                f.execution.createSession(f.actor.principal(), f.app, 1, "same-session-key"));
        assertEquals(1, f.events.size());
    }

    @Test
    void chatAcknowledgementFailureStillKeepsClaimAndNeverReplays() throws Exception {
        f.failChat = true;
        assertEquals(
                "OFFICIAL_SERVICE_HTTP_500",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        f.execution.createSession(
                                                f.actor.principal(), f.app, 1, "uncertain-chat"))
                        .getMessage());
        assertEquals(1, links());
        assertEquals(1, f.events.size());
        f.failChat = false;
        assertEquals(
                "SESSION_PROVISIONING_RESULT_UNKNOWN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        f.execution.createSession(
                                                f.actor.principal(), f.app, 1, "uncertain-chat"))
                        .getMessage());
        assertEquals(1, f.events.size());
        assertEquals(0, f.turns.get());
    }
}
