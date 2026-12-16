package io.agentstudio.platform.config;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.Map;

class ModelStartupRecoveryPolicyTest {
    @Test
    void defaultAndExplicitEnabledRecoverPreviousRuns() {
        assertTrue(new PlatformConfiguration(Map.of()).modelRecoveryEnabled());
        assertTrue(policy("true").modelRecoveryEnabled());
    }

    @Test
    void isolatedStartupMustOptOutExplicitly() {
        assertFalse(policy("false").modelRecoveryEnabled());
        for (var bad : new String[] {"", "0", "FALSE", "no", " false "})
            assertThrows(IllegalArgumentException.class, () -> policy(bad).modelRecoveryEnabled());
    }

    private PlatformConfiguration policy(String value) {
        return new PlatformConfiguration(Map.of("STUDIO_MODEL_RECOVERY_ENABLED", value));
    }
}
