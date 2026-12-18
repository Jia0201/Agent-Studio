package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.applications.AgentApiKeys;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.models.ModelApi;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** API-key-only published channel. No raw official model/tool events cross this boundary. */
public final class ExternalAgentApi {
    static final Set<String> TERMINAL =
            Set.of("succeeded", "failed", "cancelled", "timed_out", "unknown");
    final Resources resources;
    final PublishedExecution execution;
    final AgentApiKeys keys;
    final Accounts accounts;
    final long streamMillis, pollMillis;
    final Map<String, Integer> connections = new HashMap<>();

    public ExternalAgentApi(Resources resources, PublishedExecution execution, Accounts accounts) {
        this(resources, execution, accounts, 300000, 2000);
    }

    ExternalAgentApi(
            Resources resources,
            PublishedExecution execution,
            Accounts accounts,
            long streamMillis,
            long pollMillis) {
        this.resources = resources;
        this.execution = execution;
        this.accounts = accounts;
        this.keys = new AgentApiKeys(resources);
        this.streamMillis = streamMillis;
        this.pollMillis = pollMillis;
    }

    public static boolean owns(String path) {
        return path.startsWith("/agent/chat_stream/");
    }

    record Access(Accounts.Actor actor, String keyId) {}

    Access authenticate(String authorization, String space, String app) throws Exception {
        if (authorization == null || !authorization.startsWith("Bearer "))
            throw fail(401, "INVALID_API_KEY");
        var scope = keys.authorize(authorization.substring(7), space, app);
        var actor =
                resources.db.read(
                        c -> {
                            var context =
                                    one(
                                            c,
                                            Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                                            scope.userId(),
                                            space);
                            if (context == null
                                    || !text(context, "tenant_id").equals(scope.tenantId()))
                                throw fail(403, "API_KEY_SCOPE_DENIED");
                            return Accounts.actor(context, "");
                        });
        return new Access(actor, scope.keyId());
    }

    JsonNode send(Access access, String app, String key, JsonNode input) throws Exception {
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
        var sent = execution.send(actor, app, session, message, requestKey, true, execution.files(input));
        if (session == null) {
            String selected = sent.path("sessionId").asText();
            resources.db.tx(
                    c -> {
                        resources.writeContext(c, actor);
                        String scope =
                                ConfigurationStore.hash(
                                        "external-session:"
                                                + actor.tenantId()
                                                + ":"
                                                + actor.spaceId()
                                                + ":"
                                                + access.keyId());
                        String digest = ConfigurationStore.hash(json(input));
                        var previous =
                                one(
                                        c,
                                        "SELECT digest FROM studio_biz_request_view WHERE"
                                                + " actor_id=? AND scope_id=? AND request_key=?",
                                        actor.userId(),
                                        scope,
                                        requestKey);
                        if (previous != null) {
                            if (!text(previous, "digest").equals(digest))
                                throw fail(409, "IDEMPOTENCY_CONFLICT");
                            return null;
                        }
                        var binding =
                                resources.save(
                                        c,
                                        actor,
                                        "external-session",
                                        null,
                                        node(
                                                Map.of(
                                                        "keyId",
                                                        access.keyId(),
                                                        "applicationId",
                                                        app,
                                                        "sessionId",
                                                        selected)),
                                        null);
                        update(
                                c,
                                "INSERT INTO studio_biz_request_view"
                                    + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                    + " (?,?,?,?,?)",
                                actor.userId(),
                                scope,
                                requestKey,
                                digest,
                                io.agentstudio.platform.persistence.Jdbc.document(c,json(binding)));
                        return null;
                    });
        }
        return sent;
    }

    private void requireSession(Access access, String app, String session) throws Exception {
        var actor = access.actor();
        boolean owned = resources.db.read(c -> one(c, """
                SELECT r.id FROM studio_res_item_view r JOIN studio_res_version_view v
                ON v.resource_id=r.id AND v.revision=r.revision
                WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=?
                  AND r.kind='external-session' AND r.deleted=FALSE
                  AND JSON_VALUE(v.body_json,'$.keyId')=?
                  AND JSON_VALUE(v.body_json,'$.applicationId')=?
                  AND JSON_VALUE(v.body_json,'$.sessionId')=?
                """, actor.tenantId(), actor.spaceId(), actor.userId(), access.keyId(), app, session) != null);
        if (!owned) throw fail(404, "SESSION_NOT_FOUND");
    }

    synchronized void acquire(String key) {
        int total = connections.values().stream().mapToInt(Integer::intValue).sum();
        if (total >= 8 || connections.getOrDefault(key, 0) >= 4)
            throw fail(429, "CONCURRENCY_LIMIT");
        connections.merge(key, 1, Integer::sum);
    }

    synchronized void release(String key) {
        int count = connections.getOrDefault(key, 0);
        if (count <= 1) connections.remove(key);
        else connections.put(key, count - 1);
    }

    public void stream(HttpExchange x) throws Exception {
        if (x.getRequestURI().getRawQuery() != null) throw fail(400, "QUERY_NOT_ALLOWED");
        String[] p = x.getRequestURI().getPath().split("/", -1);
        boolean fileRequest = p.length >= 6 && p[5].equals("agent-session-files");
        if (!fileRequest && !x.getRequestMethod().equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
        if (!fileRequest && p.length != 5) throw fail(404, "ROUTE_NOT_FOUND");
        String space = RequestFields.uuid(p[3]), app = RequestFields.uuid(p[4]);
        String authorization = x.getRequestHeaders().getFirst("Authorization");
        var access = authenticate(authorization, space, app);
        if (fileRequest) {
            accounts.rate("external:" + access.keyId(), 30);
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
        accounts.rate("external:" + access.keyId(), 30);
        acquire(access.keyId());
        try {
            var receipt =
                    send(access, app, x.getRequestHeaders().getFirst("Idempotency-Key"), body);
            x.getResponseHeaders().set("Cache-Control", "no-store");
            if (!streaming) {
                Observation result;
                try {
                    result = observe(access, authorization, app, receipt, after, null);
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
                    var result = observe(access, authorization, app, receipt, after, out);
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
            String authorization,
            String app,
            JsonNode receipt,
            String cursor,
            java.io.OutputStream stream)
            throws Exception {
        String session = receipt.path("sessionId").asText();
        String runId = receipt.at("/run/id").asText("");
        long before = receipt.at("/receipt/studio/beforeSequence").asLong(-1);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(streamMillis);
        while (System.nanoTime() - deadline < 0 && !Thread.currentThread().isInterrupted()) {
            authenticate(authorization, access.actor().spaceId(), app);
            if (runId.isBlank() && before >= 0) {
                for (var run : execution.runs(access.actor(), app, session)) {
                    if (run.path("startSequence").asLong() > before
                            && PublishedExecution.matchesReceipt(receipt.path("receipt"), run)) {
                        runId = run.path("id").asText();
                        break;
                    }
                }
            }
            if (!runId.isBlank()) {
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
                var run = page.path("run");
                String status = run.path("status").asText();
                if (TERMINAL.contains(status)) {
                    String event = status.equals("succeeded") ? "run.completed" : "run.failed";
                    return new Observation(event, terminal(session, runId, run), cursor);
                }
                if (stream != null)
                    emit(stream, "run.progress",
                            node(Map.of("runId", runId, "sessionId", session, "status", status)), cursor);
            } else if (stream != null) {
                emit(stream, "run.pending",
                        node(Map.of("sessionId", session, "message", "已接收，等待执行服务创建运行")), cursor);
            }
            long remaining = deadline - System.nanoTime();
            if (remaining > 0)
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(pollMillis)));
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
                .put("message", "运行未成功，请在平台查看记录");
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
