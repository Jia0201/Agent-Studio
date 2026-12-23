package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.config.SessionMode;
import org.junit.jupiter.api.Test;

class SandboxStatusTest {
    @Test void requiresAnAvailableRuntimeWithTheConfiguredIsolationCapability() {
        var catalog = JSON.createObjectNode().put("sessionIsolation", "execution").put("pythonAnalysis", true);
        var runtime = catalog.putArray("runtimes").addObject().put("id", "agentscope")
                .put("engineId", ApplicationRuntime.AGENTSCOPE.engine).put("runner", "harness")
                .put("available", true).put("enabled", true);
        runtime.putArray("capabilities").add("execution-isolation");
        assertEquals(new SandboxStatus("execution", true, true), SandboxStatus.from(catalog, SessionMode.EXECUTION));
        assertEquals(new SandboxStatus("execution", false, false), SandboxStatus.from(catalog, SessionMode.REQUIRED));
        runtime.put("available", false);
        assertFalse(SandboxStatus.from(catalog, SessionMode.EXECUTION).available());
        runtime.put("available", true).putArray("capabilities").add("session-isolation");
        assertFalse(SandboxStatus.from(catalog, SessionMode.EXECUTION).available());
        assertNull(SandboxStatus.from(catalog.put("sessionIsolation", "unknown"), SessionMode.EXECUTION));
        assertNull(SandboxStatus.from(JSON.createObjectNode(), SessionMode.EXECUTION));
    }
}
