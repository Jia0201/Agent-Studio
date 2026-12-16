package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Thread-safe append-only event log per session supporting cursor polling and live SSE fan-out.
 */
public final class InMemoryEventStore implements RuntimeEventSink {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class SessionLog {
        final AtomicLong sequence = new AtomicLong(0);
        final List<RuntimeEvent> events = new ArrayList<>();
        final CopyOnWriteArrayList<Consumer<RuntimeEvent>> listeners = new CopyOnWriteArrayList<>();
    }

    private final Map<String, SessionLog> logs = new ConcurrentHashMap<>();

    public void forget(String sessionId) {
        logs.remove(sessionId);
    }

    // The platform projects full turns. Token previews must not displace a terminal event.
    public List<RuntimeEvent> sessionTranscript(String sessionId, long after) {
        SessionLog log = logs.get(sessionId);
        if (log == null) return List.of();
        synchronized (log.events) {
            return log.events.stream().filter(e -> e.seq() > after
                    && !"agent.output.delta".equals(e.type())).toList();
        }
    }

    @Override
    public RuntimeEvent emit(
            String sessionId,
            String type,
            String runId,
            String replyId,
            String source,
            JsonNode payload) {
        SessionLog log = logs.computeIfAbsent(sessionId, k -> new SessionLog());
        RuntimeEvent event;
        synchronized (log.events) {
            long seq = log.sequence.incrementAndGet();
            event =
                    new RuntimeEvent(
                            seq,
                            UUID.randomUUID().toString(),
                            type,
                            runId,
                            replyId,
                            source,
                            Instant.now(),
                            payload == null ? JSON.createObjectNode() : payload.deepCopy());
            log.events.add(event);
        }
        for (Consumer<RuntimeEvent> listener : log.listeners) {
            try {
                listener.accept(event);
            } catch (Exception ignored) {
                // Disconnected SSE clients are cleaned up by their subscription handles.
            }
        }
        return event;
    }

    @Override
    public List<RuntimeEvent> list(String sessionId, long after, int limit) {
        SessionLog log = logs.get(sessionId);
        if (log == null) {
            return List.of();
        }
        int cap = limit <= 0 ? 200 : Math.min(limit, 1000);
        List<RuntimeEvent> out = new ArrayList<>();
        synchronized (log.events) {
            for (RuntimeEvent event : log.events) {
                if (event.seq() > after) {
                    out.add(event);
                    if (out.size() >= cap) {
                        break;
                    }
                }
            }
        }
        return out;
    }

    @Override
    public AutoCloseable subscribe(String sessionId, long after, Consumer<RuntimeEvent> listener) {
        SessionLog log = logs.computeIfAbsent(sessionId, k -> new SessionLog());
        List<RuntimeEvent> replay;
        synchronized (log.events) {
            replay = new ArrayList<>();
            for (RuntimeEvent event : log.events) {
                if (event.seq() > after) {
                    replay.add(event);
                }
            }
            log.listeners.add(listener);
        }
        for (RuntimeEvent event : replay) {
            listener.accept(event);
        }
        return () -> log.listeners.remove(listener);
    }

    public static ObjectNode toControlPlaneJson(RuntimeEvent event) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", event.id());
        node.put("seq", event.seq());
        node.put("type", event.type());
        if (event.runId() != null) {
            node.put("runId", event.runId());
            node.put("run_id", event.runId());
        }
        if (event.replyId() != null) {
            node.put("reply_id", event.replyId());
        }
        if (event.source() != null) {
            node.put("source", event.source());
        }
        node.put("createdAt", event.occurredAt().toString());
        node.put("occurredAt", event.occurredAt().toString());
        node.set("payload", event.payload());
        return node;
    }

    public static ArrayNode toRuntimeEventArray(List<RuntimeEvent> events) {
        ArrayNode arr = JSON.createArrayNode();
        for (RuntimeEvent event : events) {
            arr.add(toControlPlaneJson(event));
        }
        return arr;
    }
}
