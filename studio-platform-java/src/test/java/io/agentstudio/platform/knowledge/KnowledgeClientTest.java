package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

/** Simulate both sides in-process. No port binding, DNS, file credentials or service are used. */
class KnowledgeClientTest {
    private final String token = UUID.randomUUID().toString();
    private final WorkspacePrincipal actor = new WorkspacePrincipal("tenant", "space", "user");
    private final AtomicLong time = new AtomicLong();
    private final AtomicInteger calls = new AtomicInteger();
    private final Map<String, String> settings = new HashMap<>(Map.of(
            "STUDIO_ENV", "test", "STUDIO_KNOWLEDGE_SERVICE_TOKEN", token,
            "STUDIO_KNOWLEDGE_PORT", "29119",
            "STUDIO_KNOWLEDGE_TRUSTED_CALLBACK_ADDRESSES", "10.99.8.1"));
    private KnowledgeClient client;
    private String ticket;
    private int status = 200;
    private String result = "{\"accepted\":true}";
    private Consumer<String> during = ignored -> {};

    private void connect() {
        var stub = new OkHttpClient.Builder().addInterceptor(chain -> {
            var request = chain.request();
            assertEquals("POST", request.method());
            assertEquals("127.0.0.1", request.url().host());
            assertEquals(29119, request.url().port());
            assertTrue(("Bearer " + token).equals(request.header("Authorization")));
            assertEquals(actor.tenantId(), request.header("X-Studio-Tenant-Id"));
            assertEquals(actor.workspaceId(), request.header("X-Studio-Space-Id"));
            assertEquals(actor.userId(), request.header("X-Studio-User-Id"));
            assertTrue(request.body().isOneShot());
            assertFalse(request.url().toString().contains(token));
            Buffer data = new Buffer();
            long expected = request.body().contentLength();
            request.body().writeTo(data);
            assertEquals(expected, data.size());
            var body = JSON.readTree(data.readUtf8());
            ticket = body.path("ticket").textValue();
            during.accept(request.url().encodedPath());
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(status).message("stub").header("Content-Type", "application/json")
                    .body(ResponseBody.create(result, MediaType.get("application/json"))).build();
        });
        client = new KnowledgeClient(new PlatformConfiguration(settings), stub, time::get);
    }

    @AfterEach
    void close() {
        if (client != null) client.close();
    }

    private void invoke(String action) throws Exception {
        var data = JSON.createObjectNode().put("request", action);
        var response = client.invoke(action, actor, data, (op, body) -> {
            calls.incrementAndGet();
            return JSON.createObjectNode().put("operation", op);
        });
        assertFalse(data.has("ticket"));
        assertTrue(response.isObject());
        assertNotNull(ticket);
    }

    private JsonNode callback(String op, int expected, Consumer<Exchange> setup) {
        return assertDoesNotThrow(() -> {
            var exchange = new Exchange(op);
            setup.accept(exchange);
            client.handle(exchange);
            assertEquals(expected, exchange.statusCode);
            var body = JSON.readTree(exchange.output.toByteArray());
            if (expected >= 400) {
                assertEquals(1, body.size());
                assertTrue(body.path("code").asText().startsWith("KNOWLEDGE_"));
                assertFalse(body.toString().contains(token));
            }
            return body;
        });
    }

    @Test
    void startsDisabledAndRejectsUntrustedOriginsAndPeers() throws Exception {
        try (var disabled = new KnowledgeClient(new PlatformConfiguration(Map.of()))) {
            assertFalse(disabled.configured());
            assertEquals("KNOWLEDGE_UNAVAILABLE", assertThrows(Failure.class,
                    () -> disabled.invoke("settings", actor, JSON.createObjectNode(), null)).getMessage());
        }
        for (String url : new String[] {"http://search.invalid", "https://169.254.169.254",
                "http://127.0.0.1:29118", "https://search.invalid/?key=" + token}) {
            settings.put("STUDIO_KNOWLEDGE_URL", url);
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> new KnowledgeClient(new PlatformConfiguration(settings)));
            assertFalse(failure.toString().contains(token));
        }
        settings.remove("STUDIO_KNOWLEDGE_URL");
        settings.put("STUDIO_KNOWLEDGE_TRUSTED_CALLBACK_ADDRESSES", "0.0.0.0");
        assertThrows(IllegalArgumentException.class, () -> new KnowledgeClient(new PlatformConfiguration(settings)));
    }

    @Test
    void searchIsLimitedToCurrentRequestScopeAndReadOperations() throws Exception {
        connect();
        during = path -> {
            assertEquals("/v1/knowledge/search", path);
            UUID.fromString(ticket);
            callback("finish", 403, e -> {});
            callback("write-vectors", 403, e -> {});
            callback("entries", 403, e -> e.headers.set("X-Studio-Knowledge-Ticket", UUID.randomUUID().toString()));
            callback("entries", 403, e -> e.headers.set("X-Studio-Tenant-Id", "other"));
            callback("entries", 403, e -> e.headers.set("X-Studio-Space-Id", "other"));
            callback("entries", 403, e -> e.headers.add("X-Studio-User-Id", "user"));
            callback("entries", 403, e -> e.headers.set("Authorization", "Bearer " + UUID.randomUUID()));
            callback("entries", 403, e -> e.headers.set("Cookie", "browser=1"));
            callback("entries", 403, e -> e.headers.set("Origin", "https://browser.invalid"));
            callback("entries", 403, e -> e.remote = "10.99.8.2");
            callback("entries", 403, e -> e.headers.set("X-Forwarded-For", "127.0.0.1"));
            callback("entries", 400, e -> e.body = "{\"x\":1,\"x\":2}");
            callback("entries", 400, e -> e.body = "{}{}");
            callback("entries", 413, e -> e.headers.set("Content-Length", "12582913"));
            assertEquals("entries", callback("entries", 200, e -> e.remote = "10.99.8.1")
                    .path("operation").asText());
        };
        invoke("search");
        callback("entries", 403, e -> {});
        assertEquals(1, calls.get());
    }

    @Test
    void buildTicketsAreBoundedByAcceptanceCompletionAndTime() throws Exception {
        connect();
        invoke("build");
        callback("begin", 200, e -> {});
        callback("begin", 409, e -> {});
        callback("write-vectors", 413, e -> e.headers.set("Content-Length", "48234497"));
        callback("finish", 200, e -> {});
        callback("fail", 403, e -> {});
        invoke("build");
        callback("fail", 200, e -> {});
        callback("begin", 403, e -> {});
        invoke("build");
        time.addAndGet(TimeUnit.MINUTES.toNanos(30));
        callback("begin", 403, e -> {});
        result = "{\"accepted\":false}";
        invoke("build");
        callback("begin", 403, e -> {});
        result = "{\"accepted\":true}";
        during = path -> callback("fail", 200, e -> {});
        invoke("build");
        callback("begin", 403, e -> {});
        assertEquals(4, calls.get());
    }

    @Test
    void neverAcceptsCallerTicketsOrForwardsInternalFailures() throws Exception {
        connect();
        assertThrows(Failure.class, () -> client.invoke("settings", actor,
                JSON.createObjectNode().put("ticket", "supplied"), null));
        assertThrows(Failure.class, () -> client.invoke("../other", actor, JSON.createObjectNode(), null));
        for (int code : new int[] {302, 401, 500, 200}) {
            status = code;
            result = "{\"debug\":\"" + token + "\"}";
            var error = assertThrows(Failure.class, () -> invoke("build"));
            assertEquals("KNOWLEDGE_UNAVAILABLE", error.getMessage());
            callback("begin", 403, e -> {});
        }
        status = 422;
        result = "{\"code\":\"KNOWLEDGE_MODEL_UNAVAILABLE\",\"detail\":\"" + token + "\"}";
        var error = assertThrows(Failure.class, () -> invoke("build"));
        assertEquals("KNOWLEDGE_MODEL_UNAVAILABLE", error.getMessage());
        assertEquals(422, error.status);
        callback("begin", 403, e -> {});
    }

    @Test
    void ordinaryCallsHaveNoTicketAndOnlyParseGetsTheUploadBudget() throws Exception {
        connect();
        result = "{\"chunks\":[]}";
        var upload = JSON.createObjectNode().put("content", new byte[3 * 1024 * 1024]);
        during = path -> {
            assertEquals("/v1/knowledge/parse", path);
            assertNull(ticket);
        };
        assertTrue(client.invoke("parse", actor, upload, null).has("chunks"));
        assertThrows(Failure.class, () -> client.invoke("settings", actor, upload, null));
    }

    @Test
    void aFailedPublicationOnlyPermitsReportingTheFailure() throws Exception {
        connect();
        client.invoke("build", actor, JSON.createObjectNode(), (op, body) -> {
            if ("finish".equals(op)) throw new Failure(409, "KNOWLEDGE_VERSION_CONFLICT");
            return JSON.createObjectNode().put("ok", true);
        });
        callback("begin", 200, e -> {});
        var error = callback("finish", 409, e -> {});
        assertEquals("KNOWLEDGE_VERSION_CONFLICT", error.path("code").textValue());
        callback("finish", 403, e -> {});
        callback("image", 403, e -> {});
        callback("fail", 200, e -> {});
        callback("fail", 403, e -> {});
    }

    @Test
    void ticketCapacityIsRecoveredAfterExpiredBuilds() throws Exception {
        connect();
        for (int i = 0; i < 128; i++) invoke("build");
        assertEquals(429, assertThrows(Failure.class, () -> invoke("build")).status);
        time.addAndGet(TimeUnit.MINUTES.toNanos(30));
        client.expire();
        invoke("build");
        client.close();
        callback("begin", 403, e -> {});
    }

    @Test
    void documentTicketsCannotReadVectorsOrOutliveTheCall() throws Exception {
        connect();
        during = path -> {
            assertEquals("/v1/knowledge/document", path);
            callback("read-vectors", 403, e -> {});
            callback("entries", 200, e -> {});
        };
        invoke("document");
        callback("entries", 403, e -> {});
        assertEquals(1, calls.get());
    }

    private final class Exchange extends HttpExchange {
        final Headers headers = new Headers();
        final Headers response = new Headers();
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final URI uri;
        String body = "{}";
        String remote = "127.0.0.1";
        int statusCode;

        Exchange(String operation) {
            uri = URI.create(KnowledgeClient.PATH + operation);
            headers.set("Authorization", "Bearer " + token);
            headers.set("X-Studio-Tenant-Id", actor.tenantId());
            headers.set("X-Studio-Space-Id", actor.workspaceId());
            headers.set("X-Studio-User-Id", actor.userId());
            headers.set("X-Studio-Knowledge-Ticket", ticket);
            headers.set("Content-Type", "application/json");
        }

        public URI getRequestURI() { return uri; }
        public String getRequestMethod() { return "POST"; }
        public Headers getRequestHeaders() { return headers; }
        public Headers getResponseHeaders() { return response; }
        public InputStream getRequestBody() {
            return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        }
        public void close() {}
        public com.sun.net.httpserver.HttpContext getHttpContext() { throw new UnsupportedOperationException(); }
        public com.sun.net.httpserver.HttpPrincipal getPrincipal() { throw new UnsupportedOperationException(); }
        public OutputStream getResponseBody() { return output; }
        public void sendResponseHeaders(int status, long length) { statusCode = status; }
        public InetSocketAddress getRemoteAddress() {
            try {
                return new InetSocketAddress(InetAddress.getByName(remote), 8000);
            } catch (IOException invalid) {
                throw new AssertionError(invalid);
            }
        }
        public InetSocketAddress getLocalAddress() { throw new UnsupportedOperationException(); }
        public int getResponseCode() { return statusCode; }
        public String getProtocol() { return "HTTP/1.1"; }
        public Object getAttribute(String key) { throw new UnsupportedOperationException(); }
        public void setAttribute(String key, Object value) { throw new UnsupportedOperationException(); }
        public void setStreams(InputStream input, OutputStream output) { throw new UnsupportedOperationException(); }
    }
}
