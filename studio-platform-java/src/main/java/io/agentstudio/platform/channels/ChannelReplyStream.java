package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

/** One authorized H5 subscription. Only the public run projection and preview text leave this adapter. */
final class ChannelReplyStream implements HttpApi.EventStream {
    @FunctionalInterface
    interface Access { void check() throws Exception; }

    private static final long CHECK = TimeUnit.SECONDS.toNanos(15);
    private static final Set<String> END = Set.of("succeeded", "failed", "cancelled", "unknown", "timed_out");
    private static final Set<String> STATE = Set.of("session.run_started", "session.status_idle",
            "session.status_terminated", "session.error", "session.interrupted", "session.requires_action",
            "session.status_requires_action", "user.tool_confirmation");
    private final PublishedExecution.PublishedStream source;
    private final String run;
    private final long after;
    private final Access access;
    private final BiFunction<String, JsonNode, JsonNode> delta;
    private final Callable<JsonNode> restore;
    private final ArrayNode evidence = ConfigurationStore.JSON.createArrayNode();
    private boolean started;

    ChannelReplyStream(PublishedExecution.PublishedStream source, String run, long after, Access access,
            BiFunction<String, JsonNode, JsonNode> delta, Callable<JsonNode> restore) {
        this.source = source;
        this.run = run;
        this.after = after;
        this.access = access;
        this.delta = delta;
        this.restore = restore;
    }

    static long cursor(String run, String after) {
        if (run == null) throw fail(400, "RUN_ID_REQUIRED");
        RequestFields.uuid(run);
        if (after == null || !after.matches("0|[1-9][0-9]{0,17}")) throw fail(400, "INVALID_CURSOR");
        return Long.parseLong(after);
    }

    static ObjectNode accepted(String session, String input, JsonNode receipt) {
        var response = ConfigurationStore.JSON.createObjectNode().put("accepted", true)
                .put("sessionId", session).putNull("run");
        var run = receipt.path("runId").textValue();
        var before = receipt.at("/studio/beforeSequence").asText();
        // Never fabricate a run or retry a write if an old idempotent receipt lacks its correlation.
        if (run != null && before.matches("0|[1-9][0-9]{0,17}"))
            response.putObject("run").put("id", run).put("sessionId", session).put("input", input)
                    .put("status", "queued").put("lastSequence", before);
        return response;
    }

    @Override
    public void write(HttpExchange exchange, Callable<WorkspacePrincipal> ignored) throws Exception {
        try (source) {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store, no-transform");
            exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                pump(out);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception disconnected) {
                // Headers are committed. End the stream without appending an error document or raw frame.
                exchange.close();
            }
        }
    }

    private void pump(OutputStream out) throws Exception {
        long checkAt = System.nanoTime() + CHECK;
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
        boolean first = true;
        int characters = 0, fragments = 0;
        while (System.nanoTime() < deadline) {
            var event = source.feed().next(Math.min(deadline, System.nanoTime() + CHECK));
            if (event == null) {
                out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                continue;
            }
            // Revalidate before the next output after a gap. Idle heartbeats do no database work.
            if (System.nanoTime() >= checkAt) {
                access.check();
                checkAt = System.nanoTime() + CHECK;
            }
            String type = LegacyExecutionProjection.type(event);
            // A fresh admission always begins with the user input. Only an explicit mid-turn
            // reconnect may need the earlier non-delta evidence to project files and approvals.
            if (first && after > 0 && !"user.message".equals(type)) {
                for (var previous : restore.call())
                    if (previous.path("seq").asLong() <= after) retain(previous);
            }
            first = false;
            if (!retain(event) || !started) continue;
            if ("agent.output.delta".equals(type) && delta != null) {
                var fragment = delta.apply(run, event);
                if (fragment != null) {
                    send(out, "delta", fragment);
                    String text = fragment.at("/payload/delta").asText();
                    characters += text.codePointCount(0, text.length());
                    JdbcTiming.recordReplyCounts(characters, ++fragments);
                }
            } else if (STATE.contains(type)) {
                var views = LegacyExecutionProjection.runs(source.link(), source.configuration(), evidence);
                if (views.size() != 1 || !run.equals(views.get(0).path("id").asText()))
                    throw fail(409, "DELIVERY_RESULT_UNKNOWN");
                var safe = GrantedExperienceExecution.safeRun(views.get(0));
                // Input in the journal may include knowledge context. H5 already has the submitted text.
                safe.remove("input");
                var state = ConfigurationStore.JSON.createObjectNode().put("runId", run)
                        .put("sessionId", source.link().get("id").asText()).put("nextCursor", event.get("seq").asText());
                state.set("run", safe);
                send(out, "state", state);
                if (END.contains(safe.path("status").asText())) return;
            }
        }
    }

    private boolean retain(JsonNode event) {
        if (!GrantedExperienceExecution.isRootOutput(event)) return false;
        String type = LegacyExecutionProjection.type(event);
        if ("session.run_started".equals(type) && started) throw fail(409, "DELIVERY_RESULT_UNKNOWN");
        if (!run.equals(event.path("runId").asText(run)) || !run.equals(event.path("run_id").asText(run))
                || !run.equals(event.at("/payload/run_id").asText(run))) return false;
        if ("agent.output.delta".equals(type)) return started;
        if ("session.run_started".equals(type)) {
            if (!run.equals(event.at("/payload/run_id").textValue())) return false;
            started = true;
        } else if (!started && !"user.message".equals(type)) return false;
        if (STATE.contains(type) || "user.message".equals(type) || "agent.message".equals(type)) {
            if (evidence.size() >= 512) throw fail(503, "STREAM_UNAVAILABLE");
            evidence.add(event);
        }
        return true;
    }

    private static void send(OutputStream out, String type, JsonNode data) throws Exception {
        out.write(("event: " + type + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
