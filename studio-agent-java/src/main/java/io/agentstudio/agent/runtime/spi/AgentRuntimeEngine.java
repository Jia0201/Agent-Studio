package io.agentstudio.agent.runtime.spi;

import com.fasterxml.jackson.databind.JsonNode;

/** Common SPI implemented by AgentScope, Pi, and Google ADK runtime engines. */
public interface AgentRuntimeEngine extends AutoCloseable {

    RuntimeKind kind();

    boolean isAvailable();

    String availabilityDetail();

    default AgentRuntimeDescriptor descriptor(boolean enabled, boolean active) {
        boolean available = enabled && isAvailable();
        String status = !enabled ? "disabled" : available ? "ready" : "degraded";
        return AgentRuntimeDescriptor.of(
                kind(), enabled, available, active, status, availabilityDetail());
    }

    JsonNode registerAgent(String tenant, String namespace, RuntimeAgentSpec spec) throws Exception;

    JsonNode getAgent(String tenant, String namespace, String agentId) throws Exception;

    RuntimeChatSession createChat(
            String tenant, String namespace, RuntimeAgentSpec spec, String title) throws Exception;

    JsonNode submitTurn(
            RuntimeChatSession session,
            RuntimeAgentSpec spec,
            String message,
            RuntimeEventSink sink)
            throws Exception;

    JsonNode interrupt(RuntimeChatSession session, String runId, RuntimeEventSink sink)
            throws Exception;

    JsonNode listEvents(RuntimeChatSession session, long after, int limit, RuntimeEventSink sink)
            throws Exception;

    JsonNode listRuntimeEvents(RuntimeChatSession session, long after, RuntimeEventSink sink)
            throws Exception;

    @Override
    default void close() {}
}
