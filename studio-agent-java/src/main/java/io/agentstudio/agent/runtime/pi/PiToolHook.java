package io.agentstudio.agent.runtime.pi;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Pi-style tool lifecycle hook (beforeToolCall / afterToolCall) inspired by
 * badlogic/pi-mono (@earendil-works/pi-agent-core).
 */
public interface PiToolHook {

    record Decision(boolean allowed, String reason) {
        public static Decision allow() {
            return new Decision(true, null);
        }

        public static Decision deny(String reason) {
            return new Decision(false, reason);
        }
    }

    default Decision beforeToolCall(String runId, String toolName, JsonNode arguments) {
        return Decision.allow();
    }

    default void afterToolCall(
            String runId, String toolName, JsonNode arguments, String result, boolean error) {}
}
