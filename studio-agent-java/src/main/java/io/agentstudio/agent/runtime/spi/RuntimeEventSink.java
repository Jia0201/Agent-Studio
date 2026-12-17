package io.agentstudio.agent.runtime.spi;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.function.Consumer;

/** Append-only event sink bridging runtime execution to polling and SSE streams. */
public interface RuntimeEventSink {

    RuntimeEvent emit(
            String sessionId,
            String type,
            String runId,
            String replyId,
            String source,
            JsonNode payload);

    List<RuntimeEvent> list(String sessionId, long after, int limit);

    default List<RuntimeEvent> sessionTranscript(String sessionId, long after) {
        return list(sessionId, after, 1000);
    }

    AutoCloseable subscribe(String sessionId, long after, Consumer<RuntimeEvent> listener);
}
