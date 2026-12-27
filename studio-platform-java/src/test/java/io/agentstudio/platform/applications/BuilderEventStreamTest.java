package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.transport.HttpApi;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

class BuilderEventStreamTest {
    @Test
    void optInOnly() {
        var headers = new Headers();
        assertFalse(HttpApi.acceptsEvents(headers));
        headers.add("Accept", "application/json, */*");
        assertFalse(HttpApi.acceptsEvents(headers));
        headers.add("Accept", "text/event-stream");
        assertTrue(HttpApi.acceptsEvents(headers));
    }

    @Test
    void flushesVisibleTextBeforeClaimFinishesAndKeepsFailuresOutOfSnapshots() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var received = new CountDownLatch(1);
        var accepted = new CountDownLatch(1);
        var disconnected = new CountDownLatch(1);
        var committed = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            try (exchange) {
                var path = exchange.getRequestURI().getPath();
                var owner = new WorkspacePrincipal("tenant", "workspace", "user");
                var response = new BuilderEventStream(owner, (delta, progress) -> {
                    if (path.equals("/invalid")) throw fail(400, "INVALID_BUILDER_COMMAND");
                    if (path.equals("/ok")) {
                        progress.accept(JSON.createObjectNode().put("step", "accepted").put("at", "2026-12-15T01:02:03Z"));
                        if (!accepted.await(10, TimeUnit.SECONDS)) throw new IllegalStateException();
                    }
                    delta.accept("第一行\n下一行");
                    progress.accept(JSON.createObjectNode().put("step", "draft").put("field", "execution")
                            .put("at", "2026-12-27T09:09:08Z"));
                    if (path.equals("/error")) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
                    if (path.equals("/private")) throw new IllegalStateException("internal data");
                    if (path.equals("/disconnect")) {
                        if (!disconnected.await(10, TimeUnit.SECONDS)) throw new IllegalStateException();
                        for (int i = 0; i < 100; i++) delta.accept("后续");
                        committed.countDown();
                    }
                    if (!received.await(10, TimeUnit.SECONDS)) throw new IllegalStateException();
                    return JSON.createObjectNode().put("revision", 1);
                });
                try {
                    response.write(exchange, () -> path.equals("/switch")
                            ? new WorkspacePrincipal("tenant", "other", "user") : owner);
                } catch (Failure early) {
                    exchange.sendResponseHeaders(early.status, -1);
                } catch (Exception unexpected) {
                    throw new AssertionError(unexpected);
                }
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var client = HttpClient.newHttpClient();
            var response = post(client, base + "/ok");
            assertEquals(200, response.statusCode());
            assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
            assertEquals("no", response.headers().firstValue("X-Accel-Buffering").orElseThrow());
            try (var reader = reader(response)) {
                var progress = next(reader);
                assertEquals("progress", progress.path("type").asText());
                assertEquals("accepted", progress.at("/record/step").asText());
                accepted.countDown();
                var first = next(reader);
                assertEquals("delta", first.path("type").asText());
                assertEquals("第一行\n下一行", first.path("text").asText());
                received.countDown();
                var done = next(reader);
                assertEquals("done", done.path("type").asText());
                assertEquals(1, done.at("/session/revision").asInt());
                assertNull(reader.readLine());
            }
            var request = HttpRequest.newBuilder(URI.create(base + "/progress"))
                    .header("Prefer", "draft-progress").POST(HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(15)).build();
            try (var reader = reader(client.send(request, HttpResponse.BodyHandlers.ofInputStream()))) {
                assertEquals("delta", next(reader).path("type").asText());
                assertEquals("draft", next(reader).at("/record/step").asText());
                assertEquals("done", next(reader).path("type").asText());
            }
            try (var reader = reader(post(client, base + "/error"))) {
                next(reader);
                var error = next(reader);
                assertEquals("error", error.path("type").asText());
                assertEquals(409, error.path("status").asInt());
                assertEquals("BUILDER_DELIVERY_RESULT_UNKNOWN", error.path("error").asText());
                assertNull(reader.readLine());
            }
            try (var reader = reader(post(client, base + "/private"))) {
                next(reader);
                var error = next(reader);
                assertEquals("BUILDER_OPERATION_FAILED", error.path("error").asText());
                assertFalse(error.toString().contains("internal data"));
            }
            var invalid = post(client, base + "/invalid");
            assertEquals(400, invalid.statusCode());
            invalid.body().close();
            try (var reader = reader(post(client, base + "/switch"))) {
                next(reader);
                var error = next(reader);
                assertEquals(401, error.path("status").asInt());
                assertFalse(error.has("session"));
            }
            try (var reader = reader(post(client, base + "/disconnect"))) {
                next(reader);
            }
            disconnected.countDown();
            assertTrue(committed.await(10, TimeUnit.SECONDS));
        } finally {
            server.stop(0);
        }
    }

    private static JsonNode next(BufferedReader reader) throws Exception {
        String line = reader.readLine();
        assertTrue(line.startsWith("data: "));
        assertEquals("", reader.readLine());
        return JSON.readTree(line.substring(6));
    }

    private static BufferedReader reader(HttpResponse<java.io.InputStream> response) {
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }

    private static HttpResponse<java.io.InputStream> post(HttpClient client, String url) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.noBody())
                .timeout(Duration.ofSeconds(15)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }
}
