package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import io.agentstudio.contracts.KnowledgeProtocol;
import io.agentstudio.contracts.KnowledgeProtocol.Callback;
import io.agentstudio.platform.config.EvaluationOrigin;
import io.agentstudio.platform.config.KnowledgeConnection;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okio.Buffer;
import okio.BufferedSink;

/** Platform-owned requests and narrowly scoped, short-lived callbacks to private resources. */
public final class KnowledgeClient implements KnowledgeProtocol.Client<WorkspacePrincipal>, HttpHandler {
    public static final String PATH = "/internal/knowledge/";
    private static final String TENANT = "X-Studio-Tenant-Id";
    private static final String SPACE = "X-Studio-Space-Id";
    private static final String USER = "X-Studio-User-Id";
    private static final String TICKET = "X-Studio-Knowledge-Ticket";
    private static final String UNAVAILABLE = "KNOWLEDGE_UNAVAILABLE";
    private static final String DENIED = "KNOWLEDGE_ACCESS_DENIED";
    private static final String INVALID = "KNOWLEDGE_INVALID_REQUEST";
    private static final int MIB = 1 << 20;
    private static final int MAX_TICKETS = 128;
    private static final long LIFETIME = MINUTES.toNanos(30);
    private static final Set<String> ACTIONS =
            Set.of("parse", "preview", "settings", "document", "search", "build", "remove", "record", "recalls");
    private static final Map<String, Set<String>> OPERATIONS = Map.of(
            "preview", Set.of("embed", "progress"),
            "document", Set.of("entries"),
            "search", Set.of("entries", "read-vectors", "embed", "describe", "rerank", "generate"),
            "build", Set.of("begin", "finish", "fail", "entries", "image", "write-vectors",
                    "read-vectors", "describe", "embed", "generate", "progress", "write-features",
                    "write-picture", "source", "checkpoint", "restore"));
    private static final Pattern ERROR = Pattern.compile("KNOWLEDGE_[A-Z0-9_]{1,72}");
    private static final ObjectReader READER = JSON.readerFor(JsonNode.class)
            .with(JSON.getFactory().copy().setStreamReadConstraints(StreamReadConstraints.builder()
                    .maxStringLength(46 * MIB).maxNestingDepth(64).maxNumberLength(128).build()))
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .without(JsonParser.Feature.AUTO_CLOSE_SOURCE)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final KnowledgeConnection settings;
    private final String token;
    private final OkHttpClient http;
    private final LongSupplier clock;
    private final Map<String, Ticket> tickets = new HashMap<>();
    private volatile boolean closed;

    public KnowledgeClient(PlatformConfiguration config) {
        this(config, new OkHttpClient.Builder(), System::nanoTime);
    }

    KnowledgeClient(PlatformConfiguration config, OkHttpClient.Builder builder, LongSupplier clock) {
        this.clock = clock;
        token = config.value("STUDIO_KNOWLEDGE_SERVICE_TOKEN");
        if (token == null) {
            settings = null;
            http = null;
            return;
        }
        if (!token.matches("[A-Za-z0-9_-]{32,128}") || Set.of("STUDIO_PLATFORM_RESOURCE_TOKEN",
                "STUDIO_EVAL_SERVICE_TOKEN", "STUDIO_OBS_PROXY_SECRET", "STUDIO_MODEL_GATEWAY_TOKEN",
                "STUDIO_MCP_PLATFORM_TOKEN").stream().anyMatch(k -> token.equals(config.value(k))))
            throw new IllegalArgumentException("Invalid STUDIO_KNOWLEDGE_SERVICE_TOKEN");
        settings = new KnowledgeConnection(config);
        http = builder.proxy(Proxy.NO_PROXY)
                .dns(EvaluationOrigin::lookup)
                .connectTimeout(settings.connectTimeoutMs, MILLISECONDS)
                .readTimeout(settings.timeoutMs, MILLISECONDS)
                .writeTimeout(settings.timeoutMs, MILLISECONDS)
                .callTimeout(settings.timeoutMs, MILLISECONDS)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .build();
    }

    public boolean configured() {
        return !closed && http != null;
    }

    public boolean trusted(InetAddress peer) {
        return configured() && settings.trusted(peer);
    }

    private static final class Ticket {
        final WorkspacePrincipal principal;
        final Set<String> operations;
        final Callback callback;
        final long created;
        long lastActivity;
        final AtomicBoolean active = new AtomicBoolean();
        boolean started, finishing;

        Ticket(WorkspacePrincipal principal, String action, Callback callback, long created) {
            this.principal = principal;
            operations = OPERATIONS.get(action);
            this.callback = callback;
            this.created = lastActivity = created;
        }

        boolean expired(long now) {
            return now - lastActivity >= LIFETIME || now - created >= MINUTES.toNanos(360);
        }
    }

    private synchronized String register(String action, WorkspacePrincipal principal, Callback callback) {
        if (!configured()) throw fail(503, UNAVAILABLE);
        expire();
        if (tickets.size() >= MAX_TICKETS) throw fail(429, "KNOWLEDGE_BUSY");
        String id = UUID.randomUUID().toString();
        tickets.put(id, new Ticket(principal, action, callback, clock.getAsLong()));
        return id;
    }

    /** Also scheduled by the server so abandoned build callbacks do not retain snapshots. */
    public synchronized void expire() {
        long now = clock.getAsLong();
        tickets.values().removeIf(ticket -> ticket.expired(now));
    }

    private synchronized void revoke(String id) {
        tickets.remove(id);
    }

    @Override
    public JsonNode invoke(String action, WorkspacePrincipal principal, ObjectNode input,
            Callback callback) throws Exception {
        if (!configured()) throw fail(503, UNAVAILABLE);
        if (action == null || !ACTIONS.contains(action) || principal == null
                || input == null || input.has("ticket")
                || OPERATIONS.containsKey(action) != (callback != null)) throw fail(400, INVALID);
        String id = callback == null ? null : register(action, principal, callback);
        boolean retain = false;
        try {
            var payload = id == null ? input : input.deepCopy().put("ticket", id);
            var bytes = new Payload(payload, (Set.of("parse", "preview").contains(action) ? 72 : 3) * MIB);
            var request = new Request.Builder()
                    .url(settings.origin + "/v1/knowledge/" + action)
                    .header("Authorization", "Bearer " + token)
                    .header(TENANT, principal.tenantId())
                    .header(SPACE, principal.workspaceId())
                    .header(USER, principal.userId())
                    .header("Accept", "application/json")
                    .post(bytes.body()).build();
            try (var response = http.newCall(request).execute()) {
                int status = response.code();
                if (response.body() == null || !json(response.header("Content-Type"))
                        || status < 200 || status >= 300 && status < 400
                        || status == 401 || status == 403) throw fail(502, UNAVAILABLE);
                var result = read(response.body().byteStream(), response.body().contentLength(),
                        status >= 400 ? 64 * 1024 : 32 * MIB, false);
                if (status >= 400) {
                    String code = result.path("code").textValue();
                    if (safe(code) && status <= 599) throw fail(status, code);
                    throw fail(502, UNAVAILABLE);
                }
                if (containsSecret(result, id)) throw fail(502, UNAVAILABLE);
                retain = "build".equals(action) && result.path("accepted").isBoolean()
                        && result.path("accepted").booleanValue();
                return result;
            }
        } catch (IOException invalid) {
            throw fail(502, UNAVAILABLE);
        } finally {
            if (id != null && !retain) revoke(id);
        }
    }

    private boolean safe(String code) {
        return code != null && ERROR.matcher(code).matches() && (token == null || !code.contains(token));
    }

    private boolean containsSecret(JsonNode node, String ticket) {
        if (node.isTextual()) return sensitive(node.textValue(), ticket);
        if (node.isObject()) {
            var names = node.fieldNames();
            while (names.hasNext()) if (sensitive(names.next(), ticket)) return true;
        }
        for (JsonNode child : node) if (containsSecret(child, ticket)) return true;
        return false;
    }

    private boolean sensitive(String text, String ticket) {
        return text.contains(token) || ticket != null && text.contains(ticket);
    }

    private static String header(Headers headers, String name) {
        var list = headers.get(name);
        if (list == null || list.size() != 1 || list.get(0).contains(",")) throw fail(403, DENIED);
        return list.get(0);
    }

    private static boolean json(String type) {
        return type != null && "application/json".equalsIgnoreCase(type.split(";", 2)[0].strip());
    }

    private void authenticate(HttpExchange exchange) {
        if (!trusted(exchange.getRemoteAddress().getAddress())) throw fail(403, DENIED);
        var headers = exchange.getRequestHeaders();
        for (String name : headers.keySet()) {
            String key = name.toLowerCase(Locale.ROOT);
            if (key.equals("cookie") || key.equals("origin") || key.equals("referer")
                    || key.equals("x-studio-request") || key.startsWith("sec-fetch-")
                    || key.equals("forwarded") || key.startsWith("x-forwarded-")
                    || key.equals("x-real-ip")) throw fail(403, DENIED);
        }
        if (!MessageDigest.isEqual(("Bearer " + token).getBytes(StandardCharsets.UTF_8),
                header(headers, "Authorization").getBytes(StandardCharsets.UTF_8)))
            throw fail(403, DENIED);
    }

    private synchronized Ticket ticket(String id, String operation, Headers headers) {
        var ticket = tickets.get(id);
        if (ticket == null || !ticket.operations.contains(operation)
                || ticket.finishing && !"fail".equals(operation)
                || ticket.expired(clock.getAsLong())
                || !ticket.principal.tenantId().equals(header(headers, TENANT))
                || !ticket.principal.workspaceId().equals(header(headers, SPACE))
                || !ticket.principal.userId().equals(header(headers, USER)))
            throw fail(403, DENIED);
        return ticket;
    }

    private JsonNode callback(HttpExchange exchange) throws Exception {
        authenticate(exchange);
        var uri = exchange.getRequestURI();
        if (!"POST".equals(exchange.getRequestMethod()) || uri.isAbsolute()
                || uri.getRawAuthority() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !uri.getRawPath().startsWith(PATH))
            throw fail(404, "KNOWLEDGE_NOT_FOUND");
        String op = uri.getRawPath().substring(PATH.length());
        var headers = exchange.getRequestHeaders();
        String id = header(headers, TICKET);
        Ticket ticket = ticket(id, op, headers);
        if (!json(header(headers, "Content-Type")) || headers.containsKey("Content-Encoding"))
            throw fail(415, INVALID);
        long size = -1;
        if (headers.containsKey("Content-Length")) {
            String length = header(headers, "Content-Length");
            if (headers.containsKey("Transfer-Encoding") || !length.matches("[0-9]{1,10}"))
                throw fail(400, INVALID);
            size = Long.parseLong(length);
        }
        int limit = (Set.of("write-vectors", "write-features", "checkpoint").contains(op) ? 46 : 12) * MIB;
        var body = read(exchange.getRequestBody(), size, limit, true);
        if (!ticket.active.compareAndSet(false, true)) throw fail(409, "KNOWLEDGE_BUSY");
        try {
            // Reading the body can span cancellation or expiry. Revalidate before dispatch.
            synchronized (this) {
                if (ticket(id, op, headers) != ticket) throw fail(403, DENIED);
                if ("begin".equals(op)) {
                    if (ticket.started) throw fail(409, "KNOWLEDGE_BUSY");
                    ticket.started = true;
                }
                // If publication fails, the worker still needs to mark this generation failed.
                if ("finish".equals(op)) ticket.finishing = true;
                if ("fail".equals(op)) revoke(id);
            }
            var result = ticket.callback.call(op, body);
            // Only productive, authorized work can extend an active build, never a search or queued job.
            if (ticket.started && Set.of("embed", "generate", "describe", "write-vectors", "write-features").contains(op)) {
                synchronized (this) {
                    long now = clock.getAsLong();
                    if (!ticket.expired(now)) ticket.lastActivity = now;
                }
            }
            if ("finish".equals(op)) revoke(id);
            if (result == null || !result.isObject() || containsSecret(result, id))
                throw fail(502, UNAVAILABLE);
            return result;
        } finally {
            ticket.active.set(false);
        }
    }

    private static JsonNode read(InputStream stream, long size, int max, boolean callback)
            throws IOException {
        if (size > max) throw tooLarge(callback);
        var input = new BoundedInput(stream, max, callback);
        JsonNode node = READER.readValue(input);
        if (node == null || !node.isObject() || size >= 0 && input.count != size) throw new IOException();
        return node;
    }

    /** Decode directly from the socket while enforcing the same limit on chunked requests. */
    private static final class BoundedInput extends FilterInputStream {
        private final int max;
        private final boolean callback;
        private int count;

        BoundedInput(InputStream in, int max, boolean callback) {
            super(in);
            this.max = max;
            this.callback = callback;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0 && ++count > max) throw tooLarge(callback);
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int len) throws IOException {
            int n = super.read(bytes, offset, Math.min(len, max - count + 1));
            if (n > 0 && (count += n) > max) throw tooLarge(callback);
            return n;
        }
    }

    private static Failure tooLarge(boolean callback) {
        return callback ? fail(413, "KNOWLEDGE_FILE_TOO_LARGE") : fail(502, UNAVAILABLE);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        int status = 200;
        Payload payload;
        try {
            var result = callback(exchange);
            String path = exchange.getRequestURI().getRawPath();
            int limit = path.equals(PATH + "image") || path.equals(PATH + "source")
                    || path.equals(PATH + "entries") || path.equals(PATH + "read-vectors")
                    ? 72 * MIB : 12 * MIB;
            payload = new Payload(result, limit);
        } catch (Failure failure) {
            status = failure.status >= 400 && failure.status <= 599 ? failure.status : 500;
            payload = new Payload(Map.of("code", safe(failure.getMessage()) ? failure.getMessage()
                    : UNAVAILABLE), 1024);
        } catch (IOException malformed) {
            status = 400;
            payload = new Payload(Map.of("code", INVALID), 1024);
        } catch (Exception failed) {
            if (failed instanceof InterruptedException) Thread.currentThread().interrupt();
            status = 503;
            payload = new Payload(Map.of("code", UNAVAILABLE), 1024);
        }
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "application/json; charset=utf-8");
            headers.set("Cache-Control", "no-store");
            if (status >= 400) headers.set("Connection", "close");
            exchange.sendResponseHeaders(status, payload.size());
            payload.send(exchange.getResponseBody());
        }
    }

    /** Bounded segmented JSON encoding. No additional contiguous copy of a 50 MiB upload. */
    private static final class Payload extends OutputStream {
        private final Buffer data = new Buffer();
        private final int max;

        Payload(Object value, int max) throws IOException {
            this.max = max;
            JSON.writeValue(this, value);
        }

        long size() { return data.size(); }

        @Override
        public void write(int value) {
            if (data.size() >= max) throw tooLarge(true);
            data.writeByte(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            if (data.size() + length > max) throw tooLarge(true);
            data.write(bytes, offset, length);
        }

        void send(OutputStream out) throws IOException {
            data.inputStream().transferTo(out);
        }

        RequestBody body() {
            return new RequestBody() {
                public boolean isOneShot() { return true; }
                public long contentLength() { return size(); }
                public MediaType contentType() { return MediaType.get("application/json"); }
                public void writeTo(BufferedSink sink) throws IOException { sink.writeAll(data); }
            };
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        tickets.clear();
        if (http != null) {
            http.dispatcher().cancelAll();
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }
}
