package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import io.agentstudio.platform.config.SessionMode;

/** Project only the gateway's isolation and script capabilities, never bindings or upstream details. */
public record SandboxStatus(String mode, boolean available, boolean scripts) {
    static SandboxStatus from(JsonNode catalog, SessionMode configured) {
        if (catalog == null || !catalog.path("runtimes").isArray()) return null;
        String reported = catalog.path("sessionIsolation").textValue();
        for (var mode : SessionMode.values()) {
            if (!mode.setting.equals(reported)) continue;
            var pi = mode == SessionMode.EXECUTION ? ApplicationRuntime.PI_NATIVE : ApplicationRuntime.PI;
            boolean available = mode == configured && (ApplicationRuntime.AGENTSCOPE.available(catalog, mode)
                    || pi.available(catalog, mode) || ApplicationRuntime.GOOGLE_ADK.available(catalog, mode));
            return new SandboxStatus(reported, available,
                    available && mode.scoped() && BooleanNode.TRUE.equals(catalog.get("pythonAnalysis")));
        }
        return null;
    }
}
