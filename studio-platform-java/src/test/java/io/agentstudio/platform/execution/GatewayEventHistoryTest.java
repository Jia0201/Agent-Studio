package io.agentstudio.platform.execution;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

class GatewayEventHistoryTest {
    private static final WorkspacePrincipal OWNER =
            new WorkspacePrincipal("tenant", "space", "user");
    private static final String SESSION = "exec_" + "a".repeat(32);

    private static OfficialServiceClient client(HttpServer server, String mode) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var scopes = ConfigurationStore.JSON.readTree("""
                [{"tenantId":"tenant","workspaceId":"space","userId":"user",
                "officialTenant":"t","officialNamespace":"ns"}]
                """);
        var origins = new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", mode));
        return new OfficialServiceClient(uri, "controlled", scopes, 4, origins)
                .runtime(uri, UUID.randomUUID().toString());
    }

    @Test
    void followsShortPagesWithGapsAndRebuildsScopeOnBothRoutes() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new CopyOnWriteArrayList<String>();
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String query = exchange.getRequestURI().getRawQuery();
                boolean dp = path.startsWith("/internal/isolated/api/sessions/");
                boolean first = query.startsWith("after=4");
                String scope = exchange.getRequestHeaders().getFirst("X-Studio-Owner");
                String user = exchange.getRequestHeaders().getFirst("X-Builder-Internal-User");
                requests.add(exchange.getRequestMethod() + " " + path + "?" + query
                        + " " + scope + " " + user);
                if (first) exchange.getResponseHeaders().add("X-Studio-Next-After", "8");
                String events = first ? "[{\"seq\":5},{\"seq\":\"8\"}]" : "[{\"seq\":19}]";
                var body = (dp ? events : "{\"events\":" + events + "}").getBytes(UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var client = client(server, "execution");
            var dp = client.runtimeHistory(OWNER, SESSION, "4");
            var cp = client.controlHistory(OWNER, SESSION, "4");
            assertEquals(3, dp.size());
            assertEquals(19, dp.at("/2/seq").asInt());
            assertEquals(dp, cp);
            String runtime = "GET /internal/isolated/api/sessions/" + SESSION + "/events?after=";
            String control = "GET /internal/isolated/api/v1/sessions/" + SESSION + "/events?after=";
            assertEquals(List.of(
                    runtime + "4 tenant/space/user namespace:t:ns",
                    runtime + "8 tenant/space/user namespace:t:ns",
                    control + "4&limit=200&tenant=t&namespace=ns tenant/space/user null",
                    control + "8&limit=200&tenant=t&namespace=ns tenant/space/user null"), requests);
            var peer = new WorkspacePrincipal("tenant", "space", "other");
            assertEquals(403, assertThrows(Failure.class,
                    () -> client.runtimeHistory(peer, SESSION, "0")).status);
            assertEquals(403, assertThrows(Failure.class,
                    () -> client.controlHistory(peer, SESSION, "0")).status);
            assertEquals(4, requests.size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void debugReadKeepsOriginalDeltaSequenceAndOptInAcrossScopedPages() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var queries = new CopyOnWriteArrayList<String>();
        server.createContext("/", exchange -> {
            try (exchange) {
                String query = exchange.getRequestURI().getRawQuery();
                queries.add(query);
                boolean first = query.startsWith("after=0&");
                if (first) exchange.getResponseHeaders().add("X-Studio-Next-After", "7");
                var body = (first ? "[{\"seq\":7}]" : """
                        [{"seq":8,"id":"event","runId":"run","run_id":"run","reply_id":"reply",
                          "createdAt":"2026-12-16T12:00:00Z","type":"agent.output.delta",
                          "payload":{"run_id":"run","reply_id":"reply","delta":"先查","reasoning":"private"}}]
                        """).getBytes(UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            for (String mode : List.of("execution", "required")) {
                String session = "execution".equals(mode) ? SESSION : "sbx_" + "a".repeat(32);
                var client = client(server, mode);
                var events = client.runtimeHistory(OWNER, session, "0", true);
                assertEquals(List.of("after=0&reply_preview=true", "after=7&reply_preview=true"), queries);
                var link = ConfigurationStore.JSON.createObjectNode().put("officialRuntimeSessionId", session);
                var delta = events.get(1);
                var projected = LegacyExecutionProjection.event(link, "run", delta, null, true);
                assertEquals("agent.output.delta", projected.get("eventType").textValue());
                assertEquals("8", projected.get("eventSequence").textValue());
                assertEquals("先查", projected.at("/payload/delta").textValue());
                assertFalse(projected.toString().contains("private"));
                assertTrue(delta.at("/payload/reasoning").isTextual());
                assertNull(LegacyExecutionProjection.event(link, "other", delta, null, true));
                assertNull(LegacyExecutionProjection.event(link, "run", delta, null, false));
                var ambiguous = (com.fasterxml.jackson.databind.node.ObjectNode) delta.deepCopy();
                ambiguous.putObject("source");
                assertNull(LegacyExecutionProjection.event(link, "run", ambiguous, null, true));
                ((com.fasterxml.jackson.databind.node.ObjectNode) delta).put("source", "child");
                assertNull(LegacyExecutionProjection.event(link, "run", delta, null, true));
                var peer = new WorkspacePrincipal("tenant", "space", "peer");
                assertEquals(403, assertThrows(Failure.class,
                        () -> client.runtimeHistory(peer, session, "0", true)).status);
                assertEquals(2, queries.size());
                queries.clear();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void nativeServiceKeepsItsOriginalSingleRequest() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var count = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                count.incrementAndGet();
                exchange.getResponseHeaders().add("X-Studio-Next-After", "99");
                var body = "[]".getBytes(UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            assertTrue(client(server, "off").runtimeHistory(OWNER, "official", "0").isEmpty());
            assertEquals(1, count.get());
        } finally {
            server.stop(0);
        }
    }

    private static GatewayEventHistory.Page page(String body, String... next) {
        return new GatewayEventHistory.Page(body.getBytes(UTF_8), List.of(next));
    }

    @Test
    void rejectsRepeatedSequencesAmbiguousOrUntrustedContinuationsAndPartialResults() {
        for (var invalid : List.of(
                page("[]", "2"),
                page("[{\"seq\":3}]", "4"),
                page("[{\"seq\":3}]", "3", "3"),
                page("[{\"seq\":3}]", "3&other=1"),
                page("[{\"seq\":3},{\"seq\":3}]"),
                page("[{\"seq\":4},{\"seq\":3}]"),
                page("[{\"seq\":2}]"),
                page("[{\"seq\":3,\"seq\":4}]"),
                page("[{\"seq\":3.0}]"),
                page("[{\"seq\":\"9999999999999999999\"}]"),
                page("{}"),
                page("[] []"))) {
            var failure = assertThrows(Failure.class,
                    () -> GatewayEventHistory.read("2", true, (cursor, left, timeout) -> invalid));
            assertEquals("OFFICIAL_EVENT_PAGE_INVALID", failure.getMessage());
        }
        for (var end : List.of(page("[]"), page("[{\"seq\":1}]"))) {
            assertThrows(Failure.class, () -> GatewayEventHistory.read("0", true,
                    (cursor, left, timeout) -> cursor.equals("0") ? page("[{\"seq\":1}]", "1") : end));
        }
    }

    @Test
    void boundsTotalPagesAndEvents() {
        var calls = new AtomicInteger();
        var failure = assertThrows(Failure.class, () -> GatewayEventHistory.read("0", true,
                (cursor, left, timeout) -> {
                    int i = calls.incrementAndGet();
                    return page("[{\"seq\":" + i + "}]", Integer.toString(i));
                }));
        assertEquals("OFFICIAL_EVENT_HISTORY_LIMIT", failure.getMessage());
        assertEquals(GatewayEventHistory.MAX_PAGES, calls.get());
        var big = page("[" + "{},".repeat(GatewayEventHistory.MAX_EVENTS) + "{}]");
        assertEquals("OFFICIAL_EVENT_HISTORY_LIMIT", assertThrows(Failure.class,
                () -> GatewayEventHistory.read("0", true, (cursor, left, timeout) -> big)).getMessage());
    }
}
