package io.agentstudio.knowledge.http;

import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static io.agentstudio.knowledge.KnowledgeSupport.fail;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import io.agentstudio.knowledge.KnowledgeSupport.Failure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Private service boundary. Only exact health probes are anonymous. */
public final class KnowledgeHttpHandler implements HttpHandler {
    private static final Logger LOG = LoggerFactory.getLogger(KnowledgeHttpHandler.class);
    private static final Logger ACCESS = LoggerFactory.getLogger("studio.access");
    private static final String PREFIX = "/v1/knowledge/";
    private static final Set<String> ACTIONS =
            Set.of("parse", "preview", "document", "search", "build", "remove", "settings", "record", "recalls");
    private static final Pattern REQUEST_ID =
            Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
    // Match the existing WorkspacePrincipal contract, including pre-UUID business identities.
    private static final Pattern PRINCIPAL = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern JSON_TYPE =
            Pattern.compile("(?i)application/json(?: *; *charset *= *(?:utf-8|\"utf-8\"))?");
    private static final int MAX_PARSE = 72 * 1024 * 1024;
    private static final int MAX_REQUEST = 3 * 1024 * 1024;
    private static final ObjectReader BODY = bodyReader();

    @FunctionalInterface
    public interface Operation {
        JsonNode handle(String action, String tenant, String space, String user, JsonNode body)
                throws Exception;
    }

    private final Operation operation;
    private final String token;
    private final byte[] authorization;
    private final Semaphore parseSlots = new Semaphore(2);

    public KnowledgeHttpHandler(String token, Operation operation) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{32,128}"))
            throw new IllegalArgumentException("Invalid STUDIO_KNOWLEDGE_SERVICE_TOKEN");
        this.token = token;
        authorization = ("Bearer " + token).getBytes(UTF_8);
        this.operation = operation;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        long started = System.nanoTime();
        String id = single(exchange.getRequestHeaders(), "X-Request-ID");
        if (!REQUEST_ID.matcher(id).matches() || id.contains(token)) id = UUID.randomUUID().toString();
        String path = exchange.getRequestURI().getRawPath();
        String action = path != null && path.startsWith(PREFIX) ? path.substring(PREFIX.length()) : "";
        String route = ACTIONS.contains(action) ? PREFIX + action : "other";
        if ("/healthz".equals(path) || "/readyz".equals(path)) route = path;
        String method = exchange.getRequestMethod();
        if (!("GET".equals(method) || "POST".equals(method))) method = "OTHER";
        try (exchange; var ignored = MDC.putCloseable("requestId", id)) {
            var headers = exchange.getResponseHeaders();
            headers.set("X-Request-ID", id);
            headers.set("Cache-Control", "private, no-store");
            headers.set("Content-Type", "application/json; charset=utf-8");
            headers.set("X-Content-Type-Options", "nosniff");
            int status = 200;
            byte[] bytes;
            try {
                var result = dispatch(exchange, path, action);
                if (result == null || !result.isObject()) throw fail(500, "KNOWLEDGE_SERVICE_ERROR");
                bytes = JSON.writeValueAsBytes(result);
            } catch (Failure failure) {
                status = failure.status >= 400 && failure.status <= 599 ? failure.status : 500;
                String code = failure.getMessage();
                if (code == null || !code.matches("KNOWLEDGE_[A-Z0-9_]{1,72}") || code.contains(token))
                    code = "KNOWLEDGE_SERVICE_ERROR";
                if (status == 401) headers.set("WWW-Authenticate", "Bearer");
                if (status >= 500)
                    LOG.warn("knowledge_request_failed path={} code={}", route, code);
                bytes = error(code);
            } catch (Exception unexpected) {
                if (unexpected instanceof InterruptedException) Thread.currentThread().interrupt();
                status = 500;
                LOG.error("knowledge_request_error path={} type={}",
                        route, unexpected.getClass().getSimpleName());
                bytes = error("KNOWLEDGE_SERVICE_ERROR");
            }
            ACCESS.info("knowledge_request method={} path={} status={} durationMs={}",
                    method, route, status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            exchange.sendResponseHeaders(status, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private JsonNode dispatch(HttpExchange exchange, String path, String action) throws Exception {
        var uri = exchange.getRequestURI();
        if (path == null || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawAuthority() != null)
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        if (path.equals("/healthz") || path.equals("/readyz")) {
            requireMethod(exchange, "GET");
            return JSON.createObjectNode()
                    .put("service", "studio-knowledge-java")
                    .put("status", path.equals("/readyz") ? "ready" : "ok");
        }

        Headers headers = exchange.getRequestHeaders();
        if (!MessageDigest.isEqual(authorization, single(headers, "Authorization").getBytes(UTF_8)))
            throw fail(401, "KNOWLEDGE_UNAUTHORIZED");
        if (!ACTIONS.contains(action)) throw fail(404, "KNOWLEDGE_ROUTE_NOT_FOUND");
        requireMethod(exchange, "POST");
        String tenant = scope(headers, "X-Studio-Tenant-Id");
        String space = scope(headers, "X-Studio-Space-Id");
        String user = scope(headers, "X-Studio-User-Id");
        boolean parse = action.equals("parse") || action.equals("preview");
        if (parse && !parseSlots.tryAcquire()) throw fail(503, "KNOWLEDGE_IMPORT_BUSY");
        try {
            var body = readBody(exchange, parse ? MAX_PARSE : MAX_REQUEST);
            return operation.handle(action, tenant, space, user, body);
        } finally {
            if (parse) parseSlots.release();
        }
    }

    private static void requireMethod(HttpExchange exchange, String method) {
        if (exchange.getRequestMethod().equals(method)) return;
        exchange.getResponseHeaders().set("Allow", method);
        throw fail(405, "KNOWLEDGE_METHOD_NOT_ALLOWED");
    }

    private static String single(Headers headers, String name) {
        var values = headers.get(name);
        return values != null && values.size() == 1 ? values.get(0) : "";
    }

    private static String scope(Headers headers, String name) {
        String value = single(headers, name);
        if (!PRINCIPAL.matcher(value).matches()) throw fail(403, "KNOWLEDGE_SCOPE_INVALID");
        return value;
    }

    private static byte[] error(String code) throws IOException {
        return JSON.writeValueAsBytes(JSON.createObjectNode().put("code", code));
    }

    private static ObjectReader bodyReader() {
        // Only this private endpoint accepts a 50 MiB file encoded as a single JSON string.
        var mapper = JSON.copy();
        mapper.getFactory().setStreamReadConstraints(
                StreamReadConstraints.builder().maxNestingDepth(128).maxStringLength(MAX_PARSE).build());
        return mapper.reader();
    }

    private static JsonNode readBody(HttpExchange exchange, int limit) throws IOException {
        var headers = exchange.getRequestHeaders();
        if (!JSON_TYPE.matcher(single(headers, "Content-Type")).matches()
                || (headers.containsKey("Content-Encoding")
                        && !"identity".equalsIgnoreCase(single(headers, "Content-Encoding"))))
            throw fail(415, "KNOWLEDGE_UNSUPPORTED_MEDIA_TYPE");
        if (headers.containsKey("Content-Length")) {
            String length = single(headers, "Content-Length");
            if (headers.containsKey("Transfer-Encoding") || !length.matches("[0-9]{1,18}"))
                throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            if (Long.parseLong(length) > limit) throw fail(413, "KNOWLEDGE_FILE_TOO_LARGE");
        }
        try (var stream = new LimitedBody(exchange.getRequestBody(), limit)) {
            JsonNode body = BODY.readTree(stream);
            if (body == null || !body.isObject()) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            return body;
        } catch (StreamConstraintsException tooLarge) {
            throw fail(413, "KNOWLEDGE_FILE_TOO_LARGE");
        } catch (JsonProcessingException malformed) {
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        }
    }

    /** Apply the byte budget while streaming, including chunked requests without Content-Length. */
    private static final class LimitedBody extends FilterInputStream {
        private int remaining;

        LimitedBody(InputStream input, int limit) {
            super(input);
            remaining = limit;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0 && --remaining < 0) throw fail(413, "KNOWLEDGE_FILE_TOO_LARGE");
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int count = super.read(bytes, offset, Math.min(remaining + 1, length));
            if (count > 0 && (remaining -= count) < 0) throw fail(413, "KNOWLEDGE_FILE_TOO_LARGE");
            return count;
        }
    }
}
