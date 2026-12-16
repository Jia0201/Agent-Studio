package io.agentstudio.agent.runtime.support;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class ModelEchoGuardTest {
    @Test void splitEchoDoesNotReachTheEventListener() {
        StringBuilder visible = new StringBuilder();
        var guard = new OpenAiCompatibleClient.EchoGuard("synthetic-test-key", visible::append);
        guard.accept("safe synthe");
        guard.accept("tic-test-");
        var failure = assertThrows(IllegalStateException.class, () -> guard.accept("key"));
        assertEquals("safe ", visible.toString());
        assertFalse(failure.getMessage().contains("synthetic"));
    }

    @Test void similarButBenignContentIsPreserved() {
        StringBuilder visible = new StringBuilder();
        var guard = new OpenAiCompatibleClient.EchoGuard("synthetic-test-key", visible::append);
        guard.accept("sy");
        guard.accept("nthetic? sy");
        guard.finish();
        assertEquals("synthetic? sy", visible.toString());
    }
}
