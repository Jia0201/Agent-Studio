package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.model.DebugCapture;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.support.SessionCall;

/** Publishes a turn's existing lifecycle events. Only the private journal may receive details. */
final class TurnEvents {
    enum Policy { METADATA, PRIVATE, PRIVATE_MASKED }

    @FunctionalInterface
    interface Operation<T> { T run() throws Exception; }

    private final String session;
    private final String run;
    private final RuntimeEventSink sink;
    private final DebugCapture capture;

    TurnEvents(String session, String run, RuntimeEventSink sink, Policy policy) {
        this.session = session;
        this.run = run;
        this.sink = sink;
        capture = new DebugCapture(policy != Policy.METADATA && sink instanceof GatewayPersistence,
                policy == Policy.PRIVATE_MASKED);
    }

    <T> T model(SessionCall transport, String reply, String source, ObjectNode metadata, long deadline, Operation<T> action) throws Exception {
        var end = metadata.deepCopy().put("status", "failed");
        sink.emit(session, "span.model_request_start", run, reply, source, metadata);
        var timing = io.agentstudio.agent.model.SessionModelProxy.observe(transport, deadline);
        capture.begin(transport);
        try {
            T value = action.run();
            end.put("status", "succeeded");
            return value;
        } finally {
            timing.writeTo(end);
            capture.finish(transport, end);
            sink.emit(session, "span.model_request_end", run, reply, source, end);
        }
    }

    void emit(String type, String reply, String source, ObjectNode metadata, Object value) {
        String field = switch (type) {
            case "tool.call", "span.agent.start" -> "input";
            case "tool.result", "span.agent.end" -> "output";
            default -> throw new IllegalArgumentException("Unsupported turn event");
        };
        var payload = metadata.deepCopy();
        capture.field(payload, field, value);
        sink.emit(session, type, run, reply, source, payload);
    }
}
