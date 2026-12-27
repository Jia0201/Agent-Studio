package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static io.agentstudio.platform.execution.LegacyExecutionProjection.*;
import static io.agentstudio.platform.persistence.Jdbc.fail;

/** A workbench stream is scoped to one verified input and one immutable version. */
final class WorkbenchTurnStream implements HttpApi.EventStream {
    private final LegacyExecutionProjection projection;
    private final Accounts.Actor actor;
    private final ExecutionLinks.SessionSnapshot session;
    private final String runId;
    private final long input;
    private final long after;
    private final JsonNode configuration;

    WorkbenchTurnStream(LegacyExecutionProjection projection, Accounts.Actor actor, String sessionId,
            String runId, long input, long after) throws Exception {
        this.projection = projection;
        this.actor = actor;
        this.runId = runId;
        this.input = input;
        this.after = after;
        this.session = projection.execution.sessionSnapshot(actor.principal(), sessionId);
        if (!session.debug() && !projection.execution.plazaSession(actor.principal(), sessionId))
            throw fail(404, "SESSION_NOT_FOUND");
        configuration = projection.configurations.get(actor.principal(), session.link().path("agentId").asText(),
                session.link().path("configurationRevision").asLong());
    }

    @Override public void write(HttpExchange x, Callable<WorkspacePrincipal> current) throws Exception {
        var owner = actor.principal();
        var link = session.link();
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        long checkAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try (var feed = projection.execution.followTurn(owner, link, runId, input - 1)) {
            x.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            x.getResponseHeaders().set("X-Accel-Buffering", "no");
            x.sendResponseHeaders(200, 0);
            try (var out = x.getResponseBody()) {
                var raw = ConfigurationStore.JSON.createArrayNode();
                LegacyExecutionProjection.Turn turn = null;
                for (JsonNode item; (item = feed.next(deadline)) != null; ) {
                    long sequence = sequence(item);
                    String kind = type(item);
                    if (sequence == input && !"user.message".equals(kind)) return;
                    if ("session.run_started".equals(kind)) {
                        if (turn != null || !runId.equals(item.at("/payload/run_id").textValue())) return;
                        turn = projection.turn(actor, link, configuration, item, new java.util.HashMap<>());
                    }
                    if (turn != null && !runId.equals(item.at("/payload/run_id").asText(runId))) continue;
                    if ("agent.output.delta".equals(kind)) {
                        feed.retainDelta(item);
                    } else {
                        if (raw.size() >= 10000) return;
                        raw.add(item);
                    }
                    if (turn == null) continue;
                    if (System.nanoTime() >= checkAt) {
                        if (!owner.equals(current.call())) return;
                        projection.configurations.requireApplication(owner, link.path("agentId").asText());
                        checkAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                    }
                    boolean snapshot = kind.startsWith("session.") || "agent.message".equals(kind);
                    var packet = ConfigurationStore.JSON.createObjectNode();
                    boolean finished = false;
                    if (snapshot) {
                        boolean ending = Set.of("session.status_idle", "session.status_terminated", "session.error",
                                "session.interrupted", "session.requires_action", "session.status_requires_action").contains(kind);
                        if (ending) projection.execution.observePushed(owner, session, raw, feed);
                        var views = runs(turn.link(), turn.configuration(), raw);
                        if (views.size() != 1 || views.get(0).path("inputEventSeq").asLong() != input) return;
                        var run = views.get(0);
                        finished = !Set.of("running", "cancel_requested").contains(run.path("status").asText());
                        if (finished) {
                            if (!owner.equals(current.call())) return;
                            projection.associations.observe(actor, link, raw);
                        }
                        packet.set("run", run);
                    }
                    if (sequence > after) {
                        var projected = event(turn.link(), runId, item, turn.configuration().at("/definition/execution"), true);
                        if (projected != null) packet.set("item", projected);
                    }
                    if (!packet.isEmpty()) send(out, packet, sequence);
                    if (finished) return;
                }
            } catch (Exception stopped) {
                if (stopped instanceof InterruptedException) Thread.currentThread().interrupt();
                // Headers committed. Close the stream, never append an HTTP error body.
            }
        }
    }

    private static void send(OutputStream out, JsonNode packet, long sequence) throws Exception {
        out.write(("id: " + sequence + "\nevent: agent.turn\ndata: " + packet + "\n\n")
                .getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
