package io.agentstudio.agent.runtime.spi;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;

/** Normalized persisted event emitted by any coexisting agent runtime. */
public record RuntimeEvent(
        long seq,
        String id,
        String type,
        String runId,
        String replyId,
        String source,
        Instant occurredAt,
        JsonNode payload) {}
