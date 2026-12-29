package io.agentstudio.modelgateway.http;

import static io.agentstudio.contracts.model.GatewayWire.*;

import io.agentstudio.contracts.model.GatewayEndpoint;
import io.agentstudio.contracts.model.GatewayStream;
import io.agentstudio.contracts.model.ModelGateway;
import io.agentstudio.contracts.model.ModelGatewayFactory.Listener;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okio.BufferedSink;
import okio.Okio;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.exceptions.InvalidHandshakeException;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshakeBuilder;
import org.java_websocket.server.WebSocketServer;

/** Authenticated multiplexed WebSocket. Only this server connects to provider HTTP endpoints. */
public final class GatewayServer extends WebSocketServer implements AutoCloseable {
    private final ModelGateway traffic;
    private final ProviderTargets targets;
    private final byte[] token;
    private final int maxRequestBytes;
    private final ThreadPoolExecutor workers;
    private final CountDownLatch startup = new CountDownLatch(1);
    private final AtomicLong connections = new AtomicLong();
    private volatile boolean started;
    private volatile Exception startupError;
    private final OkHttpClient http = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .addNetworkInterceptor(chain -> {
                var response = chain.proceed(chain.request());
                // A 503 + Retry-After: 0 can trigger an HTTP follow-up. Only a 429
                // may supply a delay to the inference caller, who owns the retry budget.
                return response.code() == 429 ? response : response.newBuilder().removeHeader("Retry-After").build();
            }).build();

    private record Peer(boolean details, Map<Long, Exchange> calls) {}

    public GatewayServer(Listener listener, String secret, ModelGateway traffic, ProviderTargets targets)
            throws IOException {
        super(new InetSocketAddress("127.0.0.1", listener.port()), 1,
                List.of(new Draft_6455(List.of(), MAX_FRAME)));
        if (secret == null || !secret.matches("[!-~]{32,512}"))
            throw new IllegalArgumentException("Model gateway identity required");
        this.traffic = traffic;
        this.targets = targets;
        token = secret.getBytes(StandardCharsets.US_ASCII);
        maxRequestBytes = listener.maxRequestBytes();
        workers = new ThreadPoolExecutor(listener.threads(), listener.threads(), listener.idleSeconds(),
                TimeUnit.SECONDS, new ArrayBlockingQueue<>(listener.backlog()), r -> {
                    var t = new Thread(r, "studio-model-gateway");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
        workers.allowCoreThreadTimeOut(true);
        setDaemon(true);
        setReuseAddr(true);
        setTcpNoDelay(true);
        setMaxPendingConnections(listener.backlog());
        start();
        try {
            if (startup.await(10, TimeUnit.SECONDS) && started) return;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        close();
        throw new IOException("Model gateway listener unavailable", startupError);
    }

    public int port() { return getPort(); }
    long connectionCount() { return connections.get(); }

    @Override public void onStart() {
        started = true;
        startup.countDown();
    }

    @Override public ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(
            WebSocket socket, Draft draft, ClientHandshake request) throws InvalidDataException {
        if (!GatewayEndpoint.PATH.equals(request.getResourceDescriptor())
                || request.hasFieldValue("Origin") || request.hasFieldValue("Cookie")
                || request.hasFieldValue("Sec-Fetch-Mode")
                || !MessageDigest.isEqual(token, request.getFieldValue(GatewayEndpoint.AUTH)
                        .getBytes(StandardCharsets.US_ASCII)))
            throw new InvalidHandshakeException("Unauthorized");
        return super.onWebsocketHandshakeReceivedAsServer(socket, draft, request);
    }

    @Override public void onOpen(WebSocket socket, ClientHandshake request) {
        socket.setAttachment(new Peer("1".equals(request.getFieldValue(DETAIL)), new ConcurrentHashMap<>()));
        connections.incrementAndGet();
    }

    @Override public void onMessage(WebSocket socket, String text) { socket.close(1003); }

    @Override public void onMessage(WebSocket socket, ByteBuffer bytes) {
        Peer peer = socket.getAttachment();
        var calls = peer.calls();
        try {
            var frame = decode(bytes);
            if (frame.type() == OPEN) {
                var exchange = new Exchange(socket, frame.id(), peer);
                if (calls.putIfAbsent(frame.id(), exchange) != null) throw new IOException();
                try {
                    workers.execute(() -> exchange.run(frame));
                } catch (RejectedExecutionException busy) {
                    calls.remove(frame.id());
                    exchange.reject(503);
                }
                return;
            }
            var exchange = calls.get(frame.id());
            if (exchange == null) return; // Late ACK, upload or cancel for an already finished call.
            if (frame.type() == CANCEL) exchange.cancel();
            else exchange.stream.receive(frame);
        } catch (IOException | RuntimeException invalid) {
            socket.close(1002);
        }
    }

    @Override public void onClose(WebSocket socket, int code, String reason, boolean remote) {
        Peer peer = socket.getAttachment();
        if (peer != null) peer.calls().values().forEach(Exchange::cancel);
    }

    @Override public void onError(WebSocket socket, Exception error) {
        if (!started) {
            startupError = error;
            startup.countDown();
        }
        if (socket != null) socket.close(1011);
    }

    private final class Exchange {
        private final WebSocket socket;
        private final Peer peer;
        private final long id;
        private final GatewayStream stream;
        private volatile Call call;
        private volatile boolean cancelled;
        private volatile long deadline;
        private boolean admitted;
        private boolean responded;
        private volatile boolean uploading;
        private boolean success;
        private UsageMeter usage;

        Exchange(WebSocket socket, long id, Peer peer) {
            this.socket = socket;
            this.peer = peer;
            this.id = id;
            stream = new GatewayStream(id, bytes -> {
                if (!socket.isOpen()) throw new IOException("Gateway disconnected");
                socket.send(bytes);
            }, () -> cancelled || !socket.isOpen() || deadline != 0 && System.nanoTime() - deadline >= 0);
        }

        void cancel() {
            cancelled = true;
            stream.abort();
            var current = call;
            if (current != null) current.cancel();
        }

        void run(Frame open) {
            boolean relayed = false;
            try {
                if (cancelled) return;
                Request request;
                try {
                    request = decodeRequest(open);
                } catch (IOException | IllegalArgumentException invalid) {
                    reject(400);
                    return;
                }
                var policy = traffic.admit();
                if (policy == null) {
                    reject(429);
                    return;
                }
                admitted = true;
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(policy.timeoutSeconds());
                relay(request, policy.timeoutSeconds());
                relayed = true;
            } catch (Exception unavailable) {
                if (!admitted && !cancelled && socket.isOpen()) reject(503);
                else if (admitted && peer.details() && !responded && !cancelled && socket.isOpen()) {
                    // The policy deadline may already have expired. Send a safe terminal
                    // status without restarting the upload or disclosing a provider cause.
                    String category = failureCategory(unavailable, System.nanoTime() - deadline >= 0);
                    if (!uploading && (category.equals("DNS") || category.equals("CONNECTION")))
                        category = "NOT_SENT_" + category;
                    try {
                        var failure = response("TIMEOUT".equals(category) ? 504 : 502, 0, Map.of(DETAIL, category));
                        socket.send(new Frame(RESPONSE, id, failure).bytes());
                        relayed = true;
                    } catch (IOException | RuntimeException gone) { cancel(); }
                }
            } finally {
                peer.calls().remove(id, this);
                if (admitted) {
                    // Release the slot before the client can start the next call on this socket.
                    try {
                        traffic.finish(!success, usage == null ? -1 : usage.tokens());
                    } catch (Exception unavailable) {
                        org.slf4j.LoggerFactory.getLogger(GatewayServer.class)
                                .warn("model_gateway_metrics_unavailable");
                    }
                    if (!cancelled && socket.isOpen()) sendTerminal(relayed ? END : ERROR);
                }
            }
        }

        void sendTerminal(byte type) {
            try { socket.send(new Frame(type, id, new byte[0]).bytes()); }
            catch (RuntimeException gone) { cancel(); }
        }

        void reject(int status) {
            try {
                var reason = status == 429 ? "RATE_LIMIT" : "BUSY";
                respond(status, 0, peer.details() && status != 400 ? Map.of(DETAIL, reason) : Map.of());
                stream.send(END);
            } catch (IOException | RuntimeException gone) { cancel(); }
        }

        void respond(int status, long length, Map<String, String> values) throws IOException {
            stream.send(RESPONSE, response(status, length, values));
            responded = true;
        }

        private byte[] response(int status, long length, Map<String, String> values) throws IOException {
            return metadata(out -> {
                out.writeInt(status);
                out.writeLong(length);
                headers(out, values);
            });
        }

        private Request decodeRequest(Frame frame) throws IOException {
            var in = frame.input();
            String method = in.readUTF();
            if (!Set.of("POST", "GET", "DELETE").contains(method)) throw new IllegalArgumentException();
            var target = targets.validate(in.readUTF(), method);
            long length = in.readLong();
            if (length < -2 || length > maxRequestBytes) throw new IllegalArgumentException();
            var values = headers(in, REQUEST_HEADERS);
            if (values.containsKey("Cache-Control")
                    && (!method.equals("GET") || !"no-cache".equals(values.get("Cache-Control"))))
                throw new IllegalArgumentException();
            var request = new Request.Builder().url(target);
            if (!targets.allowedOrigin(target) && values.keySet().stream().anyMatch(k -> !"Accept".equals(k)))
                throw new IllegalArgumentException();
            values.forEach(request::header);
            String type = values.get("Content-Type");
            MediaType media = type == null ? null : MediaType.get(type);
            var upload = length == -2 ? null : new RequestBody() {
                @Override public MediaType contentType() { return media; }
                @Override public boolean isOneShot() { return true; }
                @Override public long contentLength() { return length; }
                @Override public void writeTo(BufferedSink sink) throws IOException {
                    uploading = true;
                    sink.writeAll(Okio.source(stream.input(maxRequestBytes)));
                }
            };
            return request.method(method, upload).build();
        }

        private void relay(Request request, int timeout) throws IOException {
            var builder = http.newBuilder().callTimeout(timeout, TimeUnit.SECONDS)
                    .readTimeout(timeout, TimeUnit.SECONDS).writeTimeout(timeout, TimeUnit.SECONDS);
            targets.pin(builder, request.url());
            call = builder.build().newCall(request);
            stream.send(READY);
            try (var response = call.execute()) {
                var values = new LinkedHashMap<String, String>();
                for (String name : PROVIDER_HEADERS) {
                    var value = response.header(name);
                    if (value != null) values.put(name, value);
                }
                if (peer.details() && response.code() == 429)
                    values.put(DETAIL, "THROTTLED:" + retryDelay(response.headers("Retry-After")));
                var body = response.body();
                long length = body == null ? 0 : body.contentLength();
                usage = new UsageMeter(response.header("Content-Type", ""));
                respond(response.code(), length, values);
                if (body != null && length != 0) {
                    var input = body.byteStream();
                    var output = stream.output();
                    byte[] bytes = new byte[CHUNK];
                    for (int n; (n = input.read(bytes)) != -1;) {
                        output.write(bytes, 0, n);
                        usage.write(bytes, n);
                        // An SSE consumer may close immediately after the native terminal event.
                        success = usage.streamCompleted() && response.isSuccessful();
                    }
                }
                success = usage.complete() && response.isSuccessful();
            }
        }
    }

    private static String failureCategory(Exception error, boolean expired) {
        if (expired || error instanceof java.net.SocketTimeoutException) return "TIMEOUT";
        if (error instanceof java.net.UnknownHostException) return "DNS";
        if (error instanceof javax.net.ssl.SSLException) return "TLS";
        if (error instanceof java.net.ConnectException) return "CONNECTION";
        return "OUTCOME_UNKNOWN";
    }

    // Return a bounded numeric hint. Never forward arbitrary provider strings to clients.
    static String retryDelay(List<String> values) {
        if (values.isEmpty()) return "0";
        if (values.size() != 1) return "none";
        var value = values.get(0).strip();
        if (value.matches("[0-9]{1,8}")) return Integer.toString(Integer.parseInt(value));
        try {
            var at = java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
            long millis = java.time.Duration.between(java.time.Instant.now(), at.toInstant()).toMillis();
            return Long.toString(Math.max(0, (millis + 999) / 1000));
        } catch (java.time.DateTimeException | ArithmeticException invalid) {
            return "none";
        }
    }

    @Override public void close() {
        try { stop(1000); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        workers.shutdownNow();
        http.dispatcher().cancelAll();
        http.connectionPool().evictAll();
        http.dispatcher().executorService().shutdownNow();
    }
}
