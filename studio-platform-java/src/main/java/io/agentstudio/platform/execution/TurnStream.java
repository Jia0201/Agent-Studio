package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.agentstudio.platform.config.GatewaySocketSettings;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.concurrent.TimeUnit;

/** A platform-internal stream. Apply the channel's output projection before returning anything to a client. */
public final class TurnStream implements AutoCloseable {
    @FunctionalInterface interface Resume { GatewayTurnSocket connect(long after, long deadline) throws Exception; }
    private final Resume resume;
    private final GatewaySocketSettings settings;
    private long retryAt;
    private GatewayTurnSocket socket;
    private long cursor;
    private int reconnects;
    private final ArrayNode deltas = ConfigurationStore.JSON.createArrayNode();
    private int retainedChars;

    /** Keep sequence continuity for the terminal observation without rebuilding every live projection. */
    public void retainDelta(JsonNode event) {
        if (deltas.size() >= 10000) return;
        int length = event.at("/payload/delta").asText("").length();
        if (length <= 65536 - retainedChars) {
            deltas.add(event);
            retainedChars += length;
        } else {
            // A sequence marker preserves span correlation but cannot be used to reconstruct text.
            deltas.addObject().put("type", "agent.output.delta").set("seq", event.get("seq"));
        }
    }

    JsonNode observationWindow(JsonNode events) {
        if (deltas.isEmpty()) return events;
        // OfficialRunExport orders the combined window and rejects non-contiguous spans.
        return ConfigurationStore.JSON.createArrayNode().addAll((ArrayNode) events).addAll(deltas);
    }

    TurnStream(GatewaySocketSettings settings, GatewayTurnSocket socket, long cursor, Resume resume) {
        this.settings = settings;
        this.socket = socket;
        this.cursor = cursor;
        this.resume = resume;
    }

    /** Deadline uses System.nanoTime. Reconnection only ever issues a read-only subscribe. */
    public JsonNode next(long deadline) throws Exception {
        while (deadline - System.nanoTime() > 0) {
            try {
                if (socket == null) {
                    if (retryAt != 0) {
                        long now = System.nanoTime();
                        long pause = Math.min(retryAt - now, deadline - now);
                        if (pause > 0) TimeUnit.NANOSECONDS.sleep(pause);
                        if (deadline - System.nanoTime() <= 0) return null;
                        retryAt = 0;
                    }
                    socket = resume.connect(cursor, deadline);
                }
                var event = socket.read(deadline);
                if (event == null) return null;
                GatewayTurns.checkRejection(event);
                long seq = event.path("seq").asLong(-1);
                if (seq < 1 || !event.path("type").isTextual()) throw new IllegalStateException();
                if (seq <= cursor) continue;
                if (seq != cursor + 1) throw new IllegalStateException();
                ArrayNode single = ConfigurationStore.JSON.createArrayNode().add(event);
                ExecutionLinks.normalizeEvents(single, null);
                cursor = seq;
                return event;
            } catch (GatewayTurns.Rejected refused) {
                close();
                throw refused;
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception unavailable) {
                close();
                if (++reconnects > settings.reconnects())
                    throw new ConfigurationStore.Failure(503, "STREAM_UNAVAILABLE");
                long backoff = (long) settings.backoffMillis() << (reconnects - 1);
                retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(backoff);
            }
        }
        return null;
    }

    public JsonNode replyDelta(String run, JsonNode event) {
        if (!"agent.output.delta".equals(event.path("type").textValue())) return null;
        return ExecutionEventProjector.experienceDelta(run, event);
    }

    @Override public void close() {
        if (socket != null) socket.close();
        socket = null;
    }
}
