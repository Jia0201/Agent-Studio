package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.agent.runtime.agentscope.AgentScopeProxyEngine;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Internal preview only. Never forward the general session transcript, thoughts, or tool events. */
final class BuilderPreviewRelay {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final Set<String> TERMINAL = Set.of(
            "session.status_idle", "session.error", "session.status_terminated", "session.interrupted");

    private final String sessionId;
    private final OutputStream out;
    private final CompletableFuture<Void> end = new CompletableFuture<>();
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private String data;
    private int bytes;

    private BuilderPreviewRelay(String sessionId, OutputStream out) {
        this.sessionId = sessionId;
        this.out = out;
    }

    static void stream(HttpExchange exchange, RuntimeChatSession session, AgentScopeProxyEngine proxy)
            throws IOException {
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/event-stream; charset=utf-8");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);
        try (var output = exchange.getResponseBody()) {
            var relay = new BuilderPreviewRelay(session.runtimeSessionId(), output);
            var subscription = proxy.builderPreviews(session, relay::receive);
            try {
                // The official event stream stays open after a turn. Release it on terminal
                // events, cancellation, or a bounded deadline even if no previews are emitted.
                CompletableFuture.anyOf(subscription, relay.end).get(90, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException lost) {
                // The platform reads the durable result separately and will not repeat the turn.
            } finally {
                subscription.cancel(true);
            }
        }
    }

    static void isolated(HttpExchange exchange, RuntimeChatSession session,
            io.agentstudio.agent.runtime.support.InMemoryEventStore store) throws Exception {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, 0);
        var queue = new java.util.concurrent.ArrayBlockingQueue<io.agentstudio.agent.runtime.spi.RuntimeEvent>(512);
        var overflow = new java.util.concurrent.atomic.AtomicBoolean();
        try (var output = exchange.getResponseBody();
                var sub = store.subscribe(session.sessionId(), 0, e -> {
                    if (!queue.offer(e)) overflow.set(true);
                })) {
            var relay = new BuilderPreviewRelay(session.sessionId(), output);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            String run = null, reply = null, message = null;
            while (!overflow.get() && System.nanoTime() < deadline) {
                var event = queue.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (event == null || TERMINAL.contains(event.type())) return;
                if (event.source() != null) continue;
                boolean modelStart = "span.model_request_start".equals(event.type());
                if (!modelStart && !"agent.output.delta".equals(event.type())) continue;
                if (reply == null) {
                    reply = event.replyId();
                    run = event.runId();
                }
                if (run == null || !run.equals(event.runId()) || reply == null || !reply.equals(event.replyId()))
                    return;
                // One reply can span several model requests separated by file tool calls.
                // Keep their text distinct without exposing any tool or model metadata.
                if (modelStart) {
                    message = null;
                    continue;
                }
                boolean first = message == null;
                if (first) message = event.id();
                var envelope = JSON.createObjectNode().put("sessionId", session.sessionId()).put("seq", -1);
                var payload = envelope.putObject("payload").put("type", "agent.message")
                        .put("event_id", message);
                if (first) relay.frame(envelope.put("type", "event_start"));
                payload.set("delta", event.payload().get("delta"));
                relay.frame(envelope.put("type", "event_delta"));
            }
        }
    }

    private void receive(byte[] chunk) {
        try {
            bytes += chunk.length;
            if (bytes > 4 * 1024 * 1024) throw new IOException();
            for (byte b : chunk) {
                if (b != '\n') {
                    if (line.size() >= 1024 * 1024) throw new IOException();
                    line.write(b);
                    continue;
                }
                String value = line.toString(StandardCharsets.UTF_8);
                line.reset();
                if (value.endsWith("\r")) value = value.substring(0, value.length() - 1);
                if (value.isEmpty() && data != null) {
                    frame(JSON.readTree(data));
                    data = null;
                    if (end.isDone()) return;
                } else if (value.startsWith("data:")) {
                    if (data != null) throw new IOException();
                    data = value.substring(5);
                }
            }
        } catch (IOException invalidOrClosed) {
            end.complete(null);
        }
    }

    private void frame(JsonNode event) throws IOException {
        if (!sessionId.equals(event.path("sessionId").textValue())) throw new IOException();
        String type = event.path("type").asText();
        if (TERMINAL.contains(type)) {
            end.complete(null);
            return;
        }
        var payload = event.path("payload");
        if (!("event_start".equals(type) || "event_delta".equals(type))
                || !event.path("seq").isIntegralNumber() || event.path("seq").asLong() != -1
                || !"agent.message".equals(payload.path("type").textValue())
                || event.hasNonNull("source") || payload.hasNonNull("source")
                || payload.hasNonNull("member_instance_id")) return;
        String id = payload.path("event_id").textValue();
        if (id == null || id.isBlank() || id.length() > 128) throw new IOException();
        var safe = JSON.createObjectNode().put("type", type).put("sessionId", sessionId).put("seq", -1);
        var content = safe.putObject("payload").put("type", "agent.message").put("event_id", id);
        if ("event_delta".equals(type)) {
            String text = payload.path("delta").textValue();
            if (text == null || text.length() > 65536) throw new IOException();
            content.put("delta", text);
        }
        out.write(("data: " + safe + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
