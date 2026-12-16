package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.config.SessionMode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SessionModeTest {
    private static final String MODE = "STUDIO_SESSION_SANDBOX_MODE";

    @Test
    void defaultIsScopedButDoesNotClaimAContainer() {
        var defaults = new ServiceOrigins(Map.of());
        assertEquals(SessionMode.EXECUTION, defaults.sessionMode());
        assertTrue(defaults.scopedSessions());
        assertFalse(defaults.isolatedSessions());
        for (var mode : SessionMode.values()) {
            var explicit = new ServiceOrigins(Map.of(MODE, mode.setting));
            assertEquals(mode, explicit.sessionMode());
            assertEquals(mode != SessionMode.OFF, explicit.scopedSessions());
            assertEquals(mode == SessionMode.REQUIRED, explicit.isolatedSessions());
        }
        for (String invalid : List.of("", " ", "optional", "EXECUTION", "off "))
            assertThrows(IllegalArgumentException.class, () -> new ServiceOrigins(Map.of(MODE, invalid)));
    }

    @Test
    void everyRuntimeChecksDirectoryAndBothReceiptsBeforeTrustingMode() {
        for (var runtime : ApplicationRuntime.values()) {
            for (var mode : List.of(SessionMode.REQUIRED, SessionMode.EXECUTION)) {
                var directory = JSON.createObjectNode().put("sessionIsolation", mode.setting);
                String runner = runtime == ApplicationRuntime.AGENTSCOPE ? "harness" : runtime.id;
                var entry = directory.putArray("runtimes").addObject().put("id", runtime.id)
                        .put("engineId", runtime.engine).put("runner", runner)
                        .put("enabled", true).put("available", true);
                String capability = mode.isolation + "-isolation";
                entry.putArray("capabilities").add(capability);
                assertTrue(runtime.available(directory, mode));
                String session = (mode == SessionMode.EXECUTION ? "exec_" : "sbx_") + "1".repeat(32);
                var chat = JSON.createObjectNode().put("sessionId", session).put("runtimeSessionId", session)
                        .put("runner", runner).put("engine", runtime.engine).put("runtime", runtime.id)
                        .put("isolation", mode.isolation);
                var turn = chat.deepCopy().put("accepted", true).put("chatId", "chat").put("runId", "run");
                assertTrue(runtime.matchesChat(chat, mode));
                assertTrue(runtime.matchesTurn(turn, mode, "chat", session, session));
                assertFalse(runtime.matchesChat(chat.deepCopy().put("runtimeSessionId", "other"), mode));
                assertFalse(runtime.matchesTurn(turn.deepCopy().put("accepted", false), mode, "chat", session, session));
                for (var other : SessionMode.values()) {
                    if (other == mode) continue;
                    assertFalse(runtime.available(directory, other));
                    assertFalse(runtime.matchesChat(chat, other));
                    assertFalse(runtime.matchesTurn(turn, other, "chat", session, session));
                    assertFalse(runtime.matchesChat(chat.deepCopy().put("isolation", other.isolation), mode));
                    assertFalse(other.matches(session, session));
                }
                entry.withArray("capabilities").add(mode == SessionMode.EXECUTION
                        ? "session-isolation" : "execution-isolation");
                assertFalse(runtime.available(directory, mode));
            }
        }
    }
}
