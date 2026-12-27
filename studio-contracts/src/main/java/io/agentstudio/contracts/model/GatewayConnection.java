package io.agentstudio.contracts.model;

import static io.agentstudio.contracts.model.GatewayWire.*;

import java.io.IOException;
import java.net.Proxy;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/** One multiplexed link per Studio process/class loader. Reconnection never replays a request. */
final class GatewayConnection extends WebSocketListener implements AutoCloseable {
    private final OkHttpClient transport = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build();
    private final GatewayEndpoint endpoint;
    private final WebSocket socket;
    private final Thread cancellations;
    private final AtomicLong ids = new AtomicLong();
    private final ConcurrentHashMap<Long, GatewayInterceptor.Exchange> pending = new ConcurrentHashMap<>();
    private volatile boolean closed;

    GatewayConnection(GatewayEndpoint endpoint) {
        this.endpoint = endpoint;
        var handshake = new Request.Builder().url(endpoint.uri().toString())
                .header(DETAIL, "1")
                .header(GatewayEndpoint.AUTH, endpoint.credential()).build();
        cancellations = new Thread(this::watchCalls, "studio-model-cancellations");
        cancellations.setDaemon(true);
        socket = transport.newWebSocket(handshake, this);
        cancellations.start();
    }

    // One watcher per link, including when an application stops reading a streaming body.
    private void watchCalls() {
        while (!closed) {
            if (pending.isEmpty()) LockSupport.park();
            else {
                pending.forEach((id, exchange) -> exchange.checkCancellation());
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            }
        }
    }

    boolean accepts(GatewayEndpoint other) {
        return !closed && endpoint.sameServer(other);
    }

    @Override public void close() {
        failAll();
        socket.cancel();
    }

    long nextId() { return ids.incrementAndGet(); }

    void register(long id, GatewayInterceptor.Exchange exchange) throws IOException {
        pending.put(id, exchange);
        LockSupport.unpark(cancellations);
        if (closed) {
            pending.remove(id);
            throw new IOException("Model gateway disconnected");
        }
    }

    void write(byte[] frame) throws IOException {
        if (closed || !socket.send(ByteString.of(frame))) {
            close();
            throw new IOException("Model gateway unavailable");
        }
    }

    void release(long id) {
        if (pending.remove(id) != null && !closed)
            socket.send(ByteString.of(new Frame(CANCEL, id, new byte[0]).bytes()));
    }

    @Override public void onMessage(WebSocket socket, ByteString bytes) {
        try {
            var frame = decode(bytes.asByteBuffer());
            var exchange = pending.get(frame.id());
            if (exchange == null) return;
            exchange.receive(frame);
            if (frame.type() == END || frame.type() == ERROR) pending.remove(frame.id());
        } catch (IOException | RuntimeException invalid) {
            close();
        }
    }

    @Override public void onMessage(WebSocket socket, String text) { close(); }

    @Override public void onClosing(WebSocket socket, int code, String reason) {
        failAll();
        socket.close(1000, null);
    }

    @Override public void onFailure(WebSocket socket, Throwable failure, Response response) { failAll(); }

    private void failAll() {
        closed = true;
        LockSupport.unpark(cancellations);
        pending.forEach((id, exchange) -> exchange.abort());
        pending.clear();
        transport.connectionPool().evictAll();
        transport.dispatcher().executorService().shutdown();
    }
}
