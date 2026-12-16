package io.agentstudio.agent.runtime.spi;

import java.time.Instant;

/** Session handle permanently pinned to the runtime engine that created it. */
public record RuntimeChatSession(
        String chatId,
        String sessionId,
        String runtimeSessionId,
        String agentId,
        String tenant,
        String namespace,
        String title,
        RuntimeKind runtimeKind,
        Instant createdAt) {

    public String engineId() {
        return runtimeKind.engineId();
    }
}
