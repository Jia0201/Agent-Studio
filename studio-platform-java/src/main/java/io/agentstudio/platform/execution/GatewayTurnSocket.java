package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import io.agentstudio.platform.config.GatewaySocketSettings;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.*;

/** Demand-driven single turn. A slow consumer cannot accumulate an unbounded queue of tokens. */
final class GatewayTurnSocket implements AutoCloseable, WebSocket.Listener {
    private static final int FRAME_LIMIT = 8 << 20;
    private static final ObjectReader FRAMES = ConfigurationStore.JSON.reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final StringBuilder frame = new StringBuilder();
    private final BlockingQueue<String> inbox = new ArrayBlockingQueue<>(2);
    private final long pingInterval;
    private final long sendTimeout;
    private long nextPing;
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private volatile boolean closing;
    private volatile Throwable transportError;
    private WebSocket socket;
    private boolean outstanding;

    private GatewayTurnSocket(GatewaySocketSettings settings) {
        pingInterval = TimeUnit.SECONDS.toNanos(settings.pingSeconds());
        sendTimeout = TimeUnit.SECONDS.toNanos(settings.sendSeconds());
        nextPing = System.nanoTime() + pingInterval;
    }

    // Submission has independent timeouts. A resumed subscription shares its caller's read deadline.
    static long budget(int seconds, long deadline) throws TimeoutException {
        long maximum = TimeUnit.SECONDS.toNanos(seconds);
        if (deadline == 0) return maximum;
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TimeoutException("Gateway read deadline reached");
        return Math.min(remaining, maximum);
    }

    static GatewayTurnSocket open(HttpClient http, HttpRequest identity, GatewaySocketSettings settings,
            JsonNode command, long deadline) throws Exception {
        var target = identity.uri();
        var uri = new URI("https".equals(target.getScheme()) ? "wss" : "ws", null,
                target.getHost(), settings.port(), target.getPath(), null, null);
        var builder = http.newWebSocketBuilder()
                .connectTimeout(Duration.ofNanos(budget(settings.connectSeconds(), deadline)));
        identity.headers().map().forEach((name, values) -> values.forEach(value -> builder.header(name, value)));
        var connection = new GatewayTurnSocket(settings);
        var handshake = builder.buildAsync(uri, connection);
        try {
            connection.socket = handshake.get(budget(settings.connectSeconds(), deadline), TimeUnit.NANOSECONDS);
            long remaining = budget(settings.sendSeconds(), deadline);
            connection.socket.sendText(command.toString(), true).get(remaining, TimeUnit.NANOSECONDS);
            return connection;
        } catch (Exception failure) {
            handshake.thenAccept(WebSocket::abort);
            // No command has left this process until the handshake succeeds.
            if (connection.socket == null && !(failure instanceof InterruptedException)) {
                if (failure.getCause() instanceof WebSocketHandshakeException refused
                        && (refused.getResponse().statusCode() == 401 || refused.getResponse().statusCode() == 403))
                    throw new GatewayTurns.Rejected(403, "GATEWAY_SCOPE_DENIED");
                if ("submit".equals(command.path("op").textValue()))
                    throw new GatewayTurns.Rejected(503, "AGENT_GATEWAY_UNAVAILABLE");
            }
            throw failure;
        }
    }

    @Override public void onOpen(WebSocket ws) { /* request one message when the reader is ready */ }

    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        if (closing) {
            ws.request(1);
            return null;
        }
        if (frame.length() + data.length() > FRAME_LIMIT) {
            ws.abort();
            inbox.offer("");
        } else {
            frame.append(data);
            if (last) {
                if (!inbox.offer(frame.toString())) ws.abort();
                frame.setLength(0);
            } else ws.request(1);
        }
        return null;
    }

    @Override public void onError(WebSocket ws, Throwable failure) {
        transportError = failure;
        closed.completeExceptionally(failure);
        inbox.offer("");
    }

    @Override public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
        closed.complete(null);
        inbox.offer("");
        return null;
    }

    JsonNode read(long deadline) throws Exception {
        // A caller may time out to send an SSE keepalive. The original demand remains valid.
        if (!outstanding) {
            socket.request(1);
            outstanding = true;
        }
        while (true) {
            long now = System.nanoTime();
            if (deadline - now <= 0) return null;
            if (nextPing - now <= 0) {
                socket.sendPing(ByteBuffer.allocate(0)).get(Math.min(deadline - now, sendTimeout), TimeUnit.NANOSECONDS);
                nextPing = System.nanoTime() + pingInterval;
                continue;
            }
            String next = inbox.poll(Math.min(deadline - now, nextPing - now), TimeUnit.NANOSECONDS);
            if (next != null) {
                outstanding = false;
                if (next.isEmpty()) throw new IOException("Gateway event socket closed", transportError);
                return FRAMES.readTree(next);
            }
        }
    }

    @Override public synchronized void close() {
        if (closing || socket.isOutputClosed()) return;
        closing = true;
        // A pending handoff has no consumer requesting frames. Drain through the peer's close reply.
        socket.request(1);
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "")
                .thenCompose(sent -> closed)
                .orTimeout(sendTimeout, TimeUnit.NANOSECONDS)
                .exceptionally(failure -> {
                    socket.abort();
                    return null;
                });
    }
}
