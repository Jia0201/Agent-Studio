package io.agentstudio.platform.channels;

import static io.agentstudio.platform.channels.ExternalAgentApi.emit;
import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.execution.TurnStream;

import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

/** One submitted turn. The client cursor suppresses output, never admission or terminal checks. */
final class ExternalTurnProjection {
    @FunctionalInterface
    interface Check { void requireCurrent() throws Exception; }

    private static final long CHECK_INTERVAL = TimeUnit.SECONDS.toNanos(15);
    private final JsonNode link, configuration, receipt;
    private final String run;
    private final OutputStream stream;
    private final Check check;
    // Keep non-delta evidence for a single terminal observation, not for each outgoing event.
    private final ArrayNode evidence = JSON.createArrayNode();
    private final ArrayNode controls = JSON.createArrayNode();
    private long cursor;
    private long checkAt = System.nanoTime() + CHECK_INTERVAL;
    private boolean started;

    ExternalTurnProjection(JsonNode link, JsonNode configuration, JsonNode receipt, String run,
            String cursor, OutputStream stream, Check check) {
        this.link = link;
        this.configuration = configuration;
        this.receipt = receipt;
        this.run = run;
        this.cursor = Long.parseLong(cursor);
        this.stream = stream;
        this.check = check;
    }

    String cursor() { return Long.toString(cursor); }

    ArrayNode evidence() { return evidence; }

    /** Returns state changes only. Text and safe deltas are emitted from their own frame. */
    JsonNode accept(JsonNode frame, TurnStream feed) throws Exception {
        String kind = frame.path("type").asText();
        if (!run.equals(frame.path("runId").asText(run))
                || !run.equals(frame.path("run_id").asText(run))
                || !run.equals(frame.at("/payload/run_id").asText(run)))
            throw fail(409, "DELIVERY_RESULT_UNKNOWN");
        boolean root = GrantedExperienceExecution.isRootOutput(frame);
        if (System.nanoTime() >= checkAt || root && (stream != null && "agent.message".equals(kind)
                || stream == null && "session.status_idle".equals(kind)
                || "session.requires_action".equals(kind) || "session.status_requires_action".equals(kind))) {
            check.requireCurrent();
            checkAt = System.nanoTime() + CHECK_INTERVAL;
        }
        long seq = frame.path("seq").asLong();
        boolean send = stream != null && seq > cursor;
        if ("agent.output.delta".equals(kind)) {
            feed.retainDelta(frame);
            if (started && send && root) {
                var delta = feed.replyDelta(run, frame);
                if (delta != null) {
                    cursor = seq;
                    emit(stream, "message.delta", delta.get("payload"), cursor());
                }
            }
            return null;
        }
        if (evidence.size() >= 10000) throw fail(503, "STREAM_UNAVAILABLE");
        evidence.add(frame);
        if ("session.run_started".equals(kind)) {
            if (started || !root || !run.equals(frame.at("/payload/run_id").textValue()))
                throw fail(409, "DELIVERY_RESULT_UNKNOWN");
            var input = LegacyExecutionProjection.inputEvent(evidence, frame);
            var proof = JSON.createObjectNode().put("id", run);
            if (input != null) {
                proof.put("inputEventSeq", input.path("seq").asText());
                if (input.path("id").isTextual() && !input.path("id").asText().isBlank())
                    proof.set("inputEventId", input.get("id"));
            }
            if (!PublishedExecution.matchesReceipt(receipt, proof)) throw fail(409, "DELIVERY_RESULT_UNKNOWN");
            started = true;
            controls.add(frame);
            cursor = Math.max(cursor, seq);
            if (send) emit(stream, "run.started", JSON.createObjectNode()
                    .put("runId", run).put("sessionId", link.get("id").asText()), cursor());
            return JSON.createObjectNode().put("status", "running");
        }
        if (!started) return null;
        if ("user.tool_confirmation".equals(kind)) {
            control(frame);
            return null;
        }
        if (!root) return null;
        if ("agent.message".equals(kind)) {
            cursor = Math.max(cursor, seq);
            if (send) {
                var output = JSON.createObjectNode();
                var text = frame.at("/payload/text");
                if (text.isTextual()) output.set("output", text);
                emit(stream, "message.completed", output, cursor());
            }
            return null;
        }
        if (!kind.startsWith("session.")) return null;
        cursor = Math.max(cursor, seq);
        return switch (kind) {
            case "session.error", "session.status_idle", "session.status_terminated" -> project(evidence, true);
            case "session.interrupted" -> {
                if ("interrupted".equals(frame.at("/payload/status").asText())) yield project(evidence, true);
                control(frame);
                yield project(controls, false);
            }
            case "session.requires_action", "session.status_requires_action" -> {
                control(frame);
                yield project(controls, false);
            }
            default -> null;
        };
    }

    private void control(JsonNode frame) {
        if (controls.size() >= 512) throw fail(503, "STREAM_UNAVAILABLE");
        controls.add(frame);
    }

    private ObjectNode project(ArrayNode events, boolean terminal) {
        var runs = LegacyExecutionProjection.runs(link, configuration, events);
        if (runs.size() != 1 || !run.equals(runs.get(0).path("id").textValue())
                || terminal && !PublishedExecution.matchesReceipt(receipt, runs.get(0)))
            throw fail(409, "DELIVERY_RESULT_UNKNOWN");
        return GrantedExperienceExecution.safeRun(runs.get(0));
    }
}
