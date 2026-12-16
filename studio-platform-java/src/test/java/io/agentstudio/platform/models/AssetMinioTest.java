package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.id;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Real MinIO client against a single-object loopback HTTP fixture. */
class AssetMinioTest {
    private final ModelAssetsTest files = new ModelAssetsTest();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String expectedPath;
    private volatile byte[] stored;
    private volatile boolean wrongSize;

    @AfterEach
    void close() {
        if (server != null) server.stop(0);
        files.stop();
    }

    private void serve(HttpExchange exchange) throws IOException {
        try {
            var input = exchange.getRequestHeaders();
            String method = exchange.getRequestMethod();
            String range = input.getFirst("Range");
            requests.add(range == null ? method : method + " " + range);
            if (!expectedPath.equals(exchange.getRequestURI().getPath())
                    || !input.containsKey("Authorization")) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            var headers = exchange.getResponseHeaders();
            headers.set("ETag", "\"fixture\"");
            headers.set("Last-Modified", "Mon, 14 Dec 2026 00:00:00 GMT");
            if ("PUT".equals(method) && "image/png".equals(input.getFirst("Content-Type"))) {
                stored = exchange.getRequestBody().readNBytes(4097);
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            byte[] bytes = stored;
            if (bytes == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            headers.set("Content-Type", "image/png");
            headers.set("Accept-Ranges", "bytes");
            if ("HEAD".equals(method)) {
                headers.set("Content-Length", Integer.toString(bytes.length + (wrongSize ? 1 : 0)));
                exchange.sendResponseHeaders(200, -1);
            } else if ("GET".equals(method) && range == null) {
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } else if ("GET".equals(method) && "bytes=3-10".equals(range)) {
                headers.set("Content-Range", "bytes 3-10/" + bytes.length);
                exchange.sendResponseHeaders(206, 8);
                exchange.getResponseBody().write(bytes, 3, 8);
            } else {
                exchange.sendResponseHeaders(400, -1);
            }
        } finally {
            exchange.close();
        }
    }

    @Test
    void privateObjectRoundTripsThroughSdkAndSurvivesSoftDeletion() throws Exception {
        files.setup();
        var owner = files.fixture.actor;
        var png = ModelAssetsTest.png();
        expectedPath = String.join("/", "", "media-test", "model-assets", owner.tenantId(),
                owner.spaceId(), owner.userId(), files.session, ContentDigests.sha256(png));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
        var blobs = ModelAssets.minio("http://127.0.0.1:" + server.getAddress().getPort(),
                id(), id(), "media-test", 4096);
        var assets = new ModelAssets(files.fixture.resources, blobs, 4096, 8192);
        var library = new AssetLibrary(assets);
        var image = assets.put(owner, files.session, null, "image.png", "image/png", png);
        assertEquals("ready", image.path("status").asText());
        assertArrayEquals(png, stored);
        assertEquals(List.of("PUT", "GET"), requests);
        var pin = ((ObjectNode) image).deepCopy().retain("id", "sessionId", "revision",
                "versionId", "sha256");
        String assetId = pin.path("id").asText();
        var other = new Accounts.Actor(id(), owner.spaceId(), owner.tenantId(), "admin", "admin",
                true, "", "", "", "");
        requests.clear();
        assertThrows(Failure.class, () -> library.read(other, pin, 4096));
        assertTrue(requests.isEmpty());
        assertArrayEquals(png, library.read(owner, pin, 4096));
        try (var part = assets.openRange(owner, assetId, 3, 8)) {
            assertEquals(8, part.length());
            assertArrayEquals(Arrays.copyOfRange(png, 3, 11), part.stream().readAllBytes());
        }
        assertEquals(List.of("GET", "HEAD", "GET bytes=3-10"), requests);

        requests.clear();
        wrongSize = true;
        assertEquals(409, assertThrows(Failure.class, () -> assets.openRange(owner, assetId, 3, 8)).status);
        assertEquals(List.of("HEAD"), requests);
        wrongSize = false;

        requests.clear();
        assertEquals("deleted", library.delete(owner, pin).path("status").asText());
        assertEquals(404, assertThrows(Failure.class, () -> library.read(owner, pin, 4096)).status);
        assertEquals(404, assertThrows(Failure.class, () -> assets.openRange(owner, assetId, 3, 8)).status);
        assertTrue(requests.isEmpty());
        assertArrayEquals(png, assets.openPin(owner, pin).bytes());
        assertEquals(List.of("GET"), requests);
    }
}
