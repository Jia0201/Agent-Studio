package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.agent.runtime.spi.AgentRuntimeEngine;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;

import java.util.UUID;

/** All transports share one binding, version, attachment and debug policy. */
record GatewayTurn(RuntimeRegistry registry, TurnEvents.Policy privateEvents) {
    /** Only checks that precede engine submission can prove that the turn was never admitted. */
    static final class Invalid extends IllegalArgumentException {}

    JsonNode submit(RuntimeChatSession session, String owner, JsonNode body) throws Exception {
        return submit(session, owner, body, System.nanoTime());
    }

    JsonNode submit(RuntimeChatSession session, String owner, JsonNode body, long receivedAt) throws Exception {
        if (!body.path("message").isTextual()) throw new Invalid();
        String expectedAgentId = body.path("expectedAgentId").textValue();
        String versionId = body.path("applicationVersionId").textValue();
        if (body.has("debugCapture") && (!registry.durable() || !"execution".equals(registry.sessionMode())
                || !body.get("debugCapture").isBoolean() || expectedAgentId == null || expectedAgentId.isBlank()))
            throw new Invalid();
        var events = body.path("debugCapture").asBoolean(false) ? privateEvents : TurnEvents.Policy.METADATA;
        if (body.has("applicationVersionId") && (!"execution".equals(registry.sessionMode())
                || expectedAgentId == null || expectedAgentId.isBlank() || versionId == null
                || !UUID.fromString(versionId).toString().equals(versionId)))
            throw new Invalid();
        if (body.has("expectedAgentId") && !session.agentId().equals(expectedAgentId)) {
            session = registry.refresh(session, owner);
            if (!session.agentId().equals(expectedAgentId)) {
                throw new IsolatedRuntimeEngine.Unavailable("RUNTIME_BINDING_MISMATCH");
            }
        }
        RuntimeAgentSpec spec = registry.sessionSpec(session);
        String message = body.get("message").textValue();
        AgentRuntimeEngine engine = registry.engine(session.runtimeKind());
        if ((body.has("fileContext") || body.has("scriptContext") || body.has("builderContext"))
                && !(engine instanceof IsolatedRuntimeEngine))
            throw new Invalid();
        return engine instanceof IsolatedRuntimeEngine sandbox
                ? sandbox.submitTurn(session, spec, message, registry.eventStore(),
                        body.get("fileContext"), body.get("scriptContext"), versionId, events, receivedAt,
                        BuilderTurnContext.read(body, spec, session.runtimeKind()))
                : engine.submitTurn(session, spec, message, registry.eventStore());
    }
}
