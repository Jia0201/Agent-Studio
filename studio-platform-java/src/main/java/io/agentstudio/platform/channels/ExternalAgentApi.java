package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.applications.AgentApiKeys;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.models.ModelApi;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.nio.charset.StandardCharsets;
import java.util.*;
import io.agentstudio.platform.config.ExternalStreamSettings;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** API-key-only published channel. No raw official model/tool events cross this boundary. */
public final class ExternalAgentApi {
    static final Set<String> TERMINAL =
            Set.of("succeeded", "failed", "cancelled", "timed_out", "unknown");
    final Resources resources;
    final PublishedExecution execution;
    final AgentApiKeys keys;
    private final AgentKeyRateLimit requests;
    private final Semaphore streams;
    private final int perKey;
    final long streamMillis;
    final Map<String, Semaphore> connections = new ConcurrentHashMap<>();

    public ExternalAgentApi(Resources resources, PublishedExecution execution, ExternalStreamSettings settings) {
        this(resources, execution, settings.timeoutMillis(), settings, System::currentTimeMillis);
    }

    ExternalAgentApi(Resources resources, PublishedExecution execution, long streamMillis) {
        this(resources, execution, streamMillis, ExternalStreamSettings.defaults(), System::currentTimeMillis);
    }

    ExternalAgentApi(Resources resources, PublishedExecution execution, long streamMillis,
            ExternalStreamSettings settings, java.util.function.LongSupplier clock) {
        this.requests = new AgentKeyRateLimit(clock, settings);
        this.streams = new Semaphore(settings.streams());
        this.perKey = settings.streamsPerKey();
        this.resources = resources;
        this.execution = execution;
        this.keys = new AgentApiKeys(resources);
        this.streamMillis = streamMillis;
    }

    public static boolean owns(String path) {
        return path.startsWith("/agent/chat_stream/");
    }

    record Access(AgentApiKeys.StreamGrant grant) {
        Accounts.Actor actor() { return grant.consumer().actor(); }
        String keyId() { return grant.consumer().keyId(); }
    }

    Access authenticate(String authorization, String space, String app) throws Exception {
        if (authorization == null || !authorization.startsWith("Bearer "))
            throw fail(401, "INVALID_API_KEY");
        return new Access(keys.authorizeStream(authorization.substring(7), space, app));
    }

    JsonNode send(Access access, String app, String key, JsonNode input) throws Exception {
        return submit(access, app, key, input).response();
    }

    private PublishedExecution.Delivery submit(Access access, String app, String key, JsonNode input) throws Exception {
        fields(input, "input", "sessionId", "fileAccess", "attachments");
        String message = required(input, "input", 32768);
        if (key == null || !key.matches("[A-Za-zA-Z0-9._:-]{1,120}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        var actor = access.actor();
        String session =
                input.hasNonNull("sessionId")
                        ? RequestFields.uuid(input.path("sessionId").asText())
                        : null;
        String requestKey =
                ConfigurationStore.hash("external:" + access.keyId() + ":" + app + ":" + key);
        if (session != null) requireSession(access, app, session);
        // The immutable receipt in ExecutionLinks prevents retransmitting an uncertain paid
        // request.
        var delivery = execution.sendPublished(actor, app, session, message, requestKey, true, execution.files(input));
        if (session == null) {
            ExternalSessionBindings.bind(resources.db, access, app, requestKey,
                    delivery.response().path("sessionId").asText(), input, delivery.owner().created());
        }
        return delivery;
    }

    private void requireSession(Access access, String app, String session) throws Exception {
        ExternalSessionBindings.require(resources.db, access, app, session);
    }

    void acquire(String key) {
        if (!streams.tryAcquire()) throw fail(429, "CONCURRENCY_LIMIT");
        try {
            connections.compute(key, (id, current) -> {
                var permits = current == null ? new Semaphore(perKey) : current;
                if (!permits.tryAcquire()) throw fail(429, "CONCURRENCY_LIMIT");
                return permits;
            });
        } catch (RuntimeException failure) {
            streams.release();
            throw failure;
        }
    }

    void release(String key) {
        connections.computeIfPresent(key, (id, permits) -> {
            permits.release();
            streams.release();
            return permits.availablePermits() == perKey ? null : permits;
        });
    }

    public void stream(HttpExchange x) throws Exception {
        if (x.getRequestURI().getRawQuery() != null) throw fail(400, "QUERY_NOT_ALLOWED");
        String[] p = x.getRequestURI().getPath().split("/", -1);
        boolean fileRequest = p.length >= 6 && p[5].equals("agent-session-files");
        if (!fileRequest && !x.getRequestMethod().equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
        boolean approval = p.length == 8 && p[5].equals("approval");
        if (!fileRequest && !approval && p.length != 5) throw fail(404, "ROUTE_NOT_FOUND");
        String space = RequestFields.uuid(p[3]), app = RequestFields.uuid(p[4]);
        String authorization = x.getRequestHeaders().getFirst("Authorization");
        var access = authenticate(authorization, space, app);
        if (!requests.admit(access.keyId(), access.grant().requestsPerSecond())) {
            x.getResponseHeaders().set("Retry-After", "1");
            throw fail(429, "RATE_LIMITED");
        }
        if (approval) {
            String session = RequestFields.uuid(p[6]), run = RequestFields.uuid(p[7]);
            requireSession(access, app, session);
            var result = execution.approval(access.actor(), app, session, run, HttpApi.body(x));
            x.getResponseHeaders().set("Cache-Control", "no-store");
            x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            var bytes = ConfigurationStore.JSON.writeValueAsBytes(result);
            x.sendResponseHeaders(200, bytes.length);
            try (var out = x.getResponseBody()) { out.write(bytes); }
            return;
        }
        if (fileRequest) {
            var response = ChannelFiles.handle(
                    x, "/agent/chat_stream/" + space + "/" + app, execution.sessionFiles(),
                    () -> execution.currentFiles(access.actor(), app, true),
                    access.actor().principal(),
                    session -> {
                        requireSession(access, app, session);
                        execution.session(access.actor(), app, session);
                    });
            if (response == null) throw fail(404, "ROUTE_NOT_FOUND");
            byte[] bytes;
            if (response.body() instanceof HttpApi.Binary binary) {
                x.getResponseHeaders().set("Content-Type", binary.type());
                bytes = binary.bytes();
            } else {
                x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                bytes = ConfigurationStore.JSON.writeValueAsBytes(response.body());
            }
            x.sendResponseHeaders(response.status(), bytes.length);
            try (var out = x.getResponseBody()) {
                out.write(bytes);
            }
            return;
        }
        var body = (ObjectNode) HttpApi.body(x, ChannelFiles.MAX_BODY);
        fields(body, "input", "sessionId", "after", "stream", "fileAccess", "attachments");
        if (body.has("stream") && !body.get("stream").isBoolean()) throw fail(400, "INVALID_STREAM");
        boolean streaming = body.path("stream").asBoolean(true);
        String after = cursor(body, x.getRequestHeaders().getFirst("Last-Event-ID"));
        // Transport preferences must never change the durable request digest or start another turn.
        body.remove(List.of("after", "stream"));
        JdbcTiming.mark(JdbcTiming.TurnPhase.AUTH);
        acquire(access.keyId());
        try {
            var delivery = submit(access, app, x.getRequestHeaders().getFirst("Idempotency-Key"), body);
            JdbcTiming.mark(JdbcTiming.TurnPhase.ACK);
            var receipt = delivery.response();
            x.getResponseHeaders().set("Cache-Control", "no-store");
            if (!streaming) {
                Observation result;
                try {
                    result = observe(access, app, delivery, after, null);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw fail(503, "STREAM_UNAVAILABLE");
                } catch (ConfigurationStore.Failure failure) {
                    if (failure.status < 500) throw failure;
                    throw fail(503, "STREAM_UNAVAILABLE");
                } catch (Exception unavailable) {
                    throw fail(503, "STREAM_UNAVAILABLE");
                }
                byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(
                        result.payload().put("nextCursor", result.cursor()));
                x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                x.sendResponseHeaders(result.event().equals("run.pending") ? 202 : 200, bytes.length);
                try (var out = x.getResponseBody()) {
                    out.write(bytes);
                }
                return;
            }

            x.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            x.getResponseHeaders().set("X-Accel-Buffering", "no");
            x.sendResponseHeaders(200, 0);
            try (var out = x.getResponseBody()) {
                emit(out, "run.accepted",
                        node(Map.of("sessionId", receipt.path("sessionId").asText(), "accepted", true)), null);
                try {
                    var result = observe(access, app, delivery, after, out);
                    emit(out, result.event(), result.payload(), result.cursor());
                } catch (java.io.IOException disconnected) {
                    /* A disconnected stream never cancels or repeats a paid turn. */
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } catch (Exception unavailable) {
                    try {
                        emit(out, "stream.error",
                                node(Map.of("code", "STREAM_UNAVAILABLE",
                                        "message", "连接中断，请核对授权后使用原幂等键重连")), null);
                    } catch (java.io.IOException ignored) {
                        // Already disconnected.
                    }
                }
            }
        } finally {
            release(access.keyId());
        }
    }

    private static String cursor(JsonNode body, String last) {
        var value = body.path("after");
        if (!value.isMissingNode() && !value.isIntegralNumber() && !value.isTextual())
            throw fail(400, "INVALID_EVENT_CURSOR");
        String after = value.asText("0");
        // Match PublishedExecution.publicEvents before dispatch, even if no run exists yet.
        if (!after.matches("[0-9]{1,18}") || last != null && !last.matches("[0-9]{1,18}"))
            throw fail(400, "INVALID_EVENT_CURSOR");
        return Long.toString(Math.max(ModelApi.cursor(after), last == null ? 0 : ModelApi.cursor(last)));
    }

    private record Observation(String event, ObjectNode payload, String cursor) {}

    /** Only the shared public projection may supply either transport's result. */
    private Observation observe(
            Access access,
            String app,
            PublishedExecution.Delivery delivery,
            String cursor,
            java.io.OutputStream stream)
            throws Exception {
        var receipt = delivery.response();
        String session = receipt.path("sessionId").asText();
        String runId = receipt.at("/run/id").asText("");
        long before = receipt.at("/receipt/studio/beforeSequence").asLong(-1);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(streamMillis);
        var admitted = receipt.path("receipt");
        if (runId.isBlank()) runId = admitted.path("runId").asText("");
        boolean push = execution.pushesTurns();
        if (push && (runId.isBlank() || before < 0)) throw fail(409, "DELIVERY_RESULT_UNKNOWN");
        try (var live = push ? delivery.open(runId, before) : null) {
            var projection = live == null ? null : new ExternalTurnProjection(
                    live.link(), live.configuration(), admitted, runId, cursor, stream,
                    () -> keys.requireCurrent(access.grant()));
            do {
                JsonNode run;
                if (live == null) {
                    // A direct native snapshot can be resumed by the caller. Never poll it.
                    if (runId.isBlank()) break;
                    var page = execution.publicEvents(access.actor(), app, session, cursor, runId);
                    if (stream != null) {
                        for (var event : page.path("items")) {
                            String type = event.path("eventType").asText();
                            String sequence = event.path("eventSequence").asText();
                            if (type.equals("agent.output.completed"))
                                emit(stream, "message.completed", event.path("payload"), sequence);
                            else if (type.equals("run.started"))
                                emit(stream, "run.started",
                                        node(Map.of("runId", runId, "sessionId", session)), sequence);
                        }
                    }
                    cursor = page.path("nextCursor").asText(cursor);
                    run = page.path("run");
                } else {
                    var frame = live.feed().next(deadline);
                    if (frame == null) break;
                    run = projection.accept(frame, live.feed());
                    if (run == null) continue;
                    cursor = projection.cursor();
                }
                String status = run.path("status").asText();
                if ("waiting_tool_confirmation".equals(status) && run.has("scriptApproval")) {
                    requireSession(access, app, session);
                    var ticket = run.get("scriptApproval");
                    var preview = execution.approval(access.actor(), app, session, runId,
                            ConfigurationStore.JSON.createObjectNode().set("approvalId",ticket.get("approvalId")));
                    var payload = ConfigurationStore.JSON.createObjectNode().put("sessionId",session)
                            .put("runId",runId).put("status",status);
                    var action = payload.putObject("scriptApproval");
                    action.setAll((ObjectNode)ticket);
                    action.set("code",preview.get("code"));
                    return new Observation("run.requires_action", payload, cursor);
                }
                if (TERMINAL.contains(status)) {
                    if (live != null) live.owner().observe(projection.evidence(), live.feed());
                    String event = status.equals("succeeded") ? "run.completed" : "run.failed";
                    return new Observation(event, terminal(session, runId, run), cursor);
                }
                if (stream != null)
                    emit(stream, "run.progress",
                            node(Map.of("runId", runId, "sessionId", session, "status", status)), cursor);
            } while (live != null && !Thread.currentThread().isInterrupted());
            if (projection != null) cursor = projection.cursor();
        }
        var pending = ConfigurationStore.JSON.createObjectNode()
                .put("sessionId", session)
                .put("status", "pending")
                .put("code", "RUN_PENDING")
                .put("message", "使用原正文、原幂等键和最新游标重连，执行未被重复提交");
        if (!runId.isBlank()) pending.put("runId", runId);
        return new Observation("run.pending", pending, cursor);
    }

    static ObjectNode terminal(String session, String runId, JsonNode run) {
        String status = run.path("status").asText();
        var result = ConfigurationStore.JSON.createObjectNode()
                .put("runId", runId)
                .put("sessionId", session)
                .put("status", status);
        ChannelFiles.project(run, result);
        if (status.equals("succeeded")) result.put("text", run.at("/result/text").asText(""));
        else result.put("code", "RUN_" + status.toUpperCase(Locale.ROOT))
                .put("message", ExecutionFailureView.message(run));
        return result;
    }

    static void emit(java.io.OutputStream out, String event, JsonNode body, String id)
            throws java.io.IOException {
        String data =
                (id == null ? "" : "id: " + id + "\n")
                        + "event: "
                        + event
                        + "\ndata: "
                        + body
                        + "\n\n";
        out.write(data.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
