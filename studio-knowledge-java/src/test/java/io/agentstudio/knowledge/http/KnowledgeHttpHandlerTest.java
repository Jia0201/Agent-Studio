package io.agentstudio.knowledge.http;

import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static io.agentstudio.knowledge.KnowledgeSupport.fail;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.UUID;

/** In-memory exchanges only. No Spring context, listener, platform or ES required. */
class KnowledgeHttpHandlerTest {
    private static final String PREFIX = "/v1/knowledge/";
    private static final String TENANT = "X-Studio-Tenant-Id";
    private static final String SPACE = "X-Studio-Space-Id";
    private static final String USER = "X-Studio-User-Id";
    private final String token = id();
    private final String tenant = id();
    private final String space = id();
    private final String user = id();
    private int calls;
    private final KnowledgeHttpHandler handler = new KnowledgeHttpHandler(
            token,
            (action, tenantId, spaceId, userId, body) -> {
                calls++;
                assertEquals(tenant, tenantId);
                assertEquals(space, spaceId);
                assertEquals(user, userId);
                return JSON.createObjectNode().put("action", action).put("object", body.isObject());
            });

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private Exchange request(String action, String body) {
        var exchange = new Exchange("POST", PREFIX + action, body);
        exchange.request.set("Content-Type", "application/json; charset=UTF-8");
        exchange.request.set("Authorization", "Bearer " + token);
        exchange.request.set(TENANT, tenant);
        exchange.request.set(SPACE, space);
        exchange.request.set(USER, user);
        return exchange;
    }

    private void rejected(Exchange request, int status) throws IOException {
        int before = calls;
        handler.handle(request);
        assertEquals(status, request.getResponseCode());
        assertEquals(1, request.json().size());
        assertTrue(request.json().path("code").asText().startsWith("KNOWLEDGE_"));
        assertEquals(before, calls);
    }

    @Test
    void anonymousProbesDoNotDispatchAndRoutesRequireExactPaths() throws IOException {
        for (String probe : List.of("/healthz", "/readyz")) {
            var exchange = new Exchange("GET", probe, "");
            handler.handle(exchange);
            assertEquals(200, exchange.getResponseCode());
            assertEquals(probe.equals("/healthz") ? "ok" : "ready", exchange.json().path("status").asText());
            assertEquals("private, no-store", exchange.response.getFirst("Cache-Control"));
            assertFalse(exchange.response.containsKey("Access-Control-Allow-Origin"));
            rejected(new Exchange("POST", probe, "{}"), 405);
        }
        rejected(new Exchange("GET", PREFIX + "settings", ""), 401);
        rejected(request("search?mode=text", "{}"), 400);
        rejected(request("search/", "{}"), 404);
        rejected(request("debug", "{}"), 404);
        rejected(request("s%65arch", "{}"), 404);
        var wrongMethod = request("settings", "{}");
        wrongMethod.method = "GET";
        rejected(wrongMethod, 405);
        assertEquals("POST", wrongMethod.response.getFirst("Allow"));
        assertEquals(0, calls);
    }

    @Test
    void forwardsOnlyAuthorizedScopeAndReturnsUnwrappedResult() throws IOException {
        for (String action : List.of("parse", "document", "search", "build", "remove", "settings")) {
            var exchange = request(action, "{\"name\":\"资料\"}");
            String requestId = id();
            exchange.request.set("X-Request-ID", requestId);
            handler.handle(exchange);
            assertEquals(200, exchange.getResponseCode());
            assertEquals(action, exchange.json().path("action").asText());
            assertTrue(exchange.json().path("object").asBoolean());
            assertEquals(requestId, exchange.response.getFirst("X-Request-ID"));
        }
        assertEquals(6, calls);
    }

    @Test
    void acceptsExistingWorkspacePrincipalBusinessIdsVerbatim() throws IOException {
        var exchange = request("settings", "{}");
        exchange.request.set(TENANT, "Tenant_1");
        exchange.request.set(SPACE, "space-2");
        exchange.request.set(USER, "u".repeat(64));
        var legacy = new KnowledgeHttpHandler(token, (action, tenantId, spaceId, userId, body) -> {
            assertEquals("Tenant_1", tenantId);
            assertEquals("space-2", spaceId);
            assertEquals("u".repeat(64), userId);
            return JSON.createObjectNode();
        });
        legacy.handle(exchange);
        assertEquals(200, exchange.getResponseCode());
        var oversized = request("settings", "{}");
        oversized.request.set(USER, "u".repeat(65));
        rejected(oversized, 403);
    }

    @Test
    void refusesMissingDuplicateOrMalformedIdentityBeforeReadingTheBody() throws IOException {
        for (String key : List.of("Authorization", TENANT, SPACE, USER)) {
            int status = key.equals("Authorization") ? 401 : 403;
            var missing = request("build", "invalid");
            missing.request.remove(key);
            rejected(missing, status);
            assertFalse(missing.bodyRead);
            var duplicate = request("search", "{}");
            duplicate.request.add(key, duplicate.request.getFirst(key));
            rejected(duplicate, status);
            var invalid = request("parse", "{}");
            invalid.request.set(key, key.equals("Authorization") ? "Bearer " + id() : "invalid/scope");
            rejected(invalid, status);
        }
    }

    @Test
    void rejectsInvalidBodiesIncludingDuplicatesAndTrailingObjects() throws IOException {
        for (String body : List.of("", "[]", "null", "{}", "{}{}", "{\"key\":1,\"key\":2}", "{")) {
            var request = request("settings", body);
            if (body.equals("{}")) {
                request.request.set("Content-Type", "text/plain");
                rejected(request, 415);
            } else rejected(request, 400);
        }
        var encoded = request("document", "{}");
        encoded.request.set("Content-Encoding", "gzip");
        rejected(encoded, 415);
    }

    @Test
    void enforcesDeclaredAndStreamedLimitsWithoutBufferingWholeRequest() throws IOException {
        var large = request("parse", "{}");
        large.request.set("Content-Length", String.valueOf(72 * 1024 * 1024 + 1));
        rejected(large, 413);
        assertFalse(large.bodyRead);
        String boundary = "{}" + " ".repeat(3 * 1024 * 1024 - 2);
        var exact = request("document", boundary);
        handler.handle(exact);
        assertEquals(200, exact.getResponseCode());
        rejected(request("document", boundary + " "), 413);
        var parse = request("parse", boundary + " ");
        handler.handle(parse);
        assertEquals(200, parse.getResponseCode());
        assertEquals(2, calls);
    }

    @Test
    void reportsOnlySafeCodesWithoutEchoingUpstreamExceptions() throws IOException {
        var guarded = new KnowledgeHttpHandler(token, (action, tenantId, spaceId, userId, body) -> {
            if (action.equals("search")) throw fail(422, "KNOWLEDGE_QUERY_INVALID");
            if (action.equals("remove")) throw fail(409, "private " + token);
            throw new IOException("sensitive payload " + token);
        });
        var known = request("search", "{}");
        guarded.handle(known);
        assertEquals(422, known.getResponseCode());
        assertEquals("KNOWLEDGE_QUERY_INVALID", known.json().path("code").asText());
        for (String action : List.of("remove", "parse")) {
            var exchange = request(action, "{}");
            exchange.request.set("X-Request-ID", token);
            guarded.handle(exchange);
            assertEquals(action.equals("remove") ? 409 : 500, exchange.getResponseCode());
            assertFalse(exchange.out.toString(UTF_8).contains(token));
            assertFalse(exchange.response.getFirst("X-Request-ID").contains(token));
            assertEquals("KNOWLEDGE_SERVICE_ERROR", exchange.json().path("code").asText());
        }
    }

    private static final class Exchange extends HttpExchange {
        private final Headers request = new Headers();
        private final Headers response = new Headers();
        private final InputStream in;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final URI uri;
        private String method;
        private boolean bodyRead;
        private int status;

        Exchange(String method, String target, String body) {
            this.method = method;
            uri = URI.create(target);
            in = new ByteArrayInputStream(body.getBytes(UTF_8));
        }

        JsonNode json() throws IOException {
            return JSON.readTree(out.toByteArray());
        }

        @Override public Headers getRequestHeaders() { return request; }
        @Override public Headers getResponseHeaders() { return response; }
        @Override public URI getRequestURI() { return uri; }
        @Override public String getRequestMethod() { return method; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() {}
        @Override public InputStream getRequestBody() { bodyRead = true; return in; }
        @Override public OutputStream getResponseBody() { return out; }
        @Override public void sendResponseHeaders(int code, long length) { status = code; }
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public int getResponseCode() { return status; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) {}
        @Override public void setStreams(InputStream i, OutputStream o) {}
        @Override public HttpPrincipal getPrincipal() { return null; }
    }
}
