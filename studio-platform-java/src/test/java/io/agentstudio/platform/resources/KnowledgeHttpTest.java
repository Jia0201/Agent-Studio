package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.knowledge.fixtures.KnowledgeDocument;
import io.agentstudio.platform.http.KnowledgeApi;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchApi;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.SequenceInputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;

class KnowledgeHttpTest {
    private static final String ORIGIN = "http://127.0.0.1:5180";
    private final HttpClient client =
            HttpClient.newBuilder()
                    .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                    .build();
    private URI root;

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(root.resolve(path))
                .header("Origin", ORIGIN)
                .header("X-Studio-Request", "1")
                .header("Content-Type", "application/json");
    }

    private JsonNode send(HttpRequest.Builder builder, int status) throws Exception {
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private JsonNode post(String path, Object body) throws Exception {
        return send(
                request(path)
                        .header("Idempotency-Key", id())
                        .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))),
                200);
    }

    @Test
    void cookieCsrfIdempotencySearchAndOriginalBytes() throws Exception {
        var fixture = new SkillPackagesApiTest();
        fixture.setup();
        var store = new ConfigurationStore(fixture.db.source);
        var service = KnowledgePeer.create(fixture.resources, fixture.api.blobs, null);
        var route = new KnowledgeApi(service);
        var accounts = new Accounts(fixture.db, true);
        var core = new WorkbenchFixture(accounts, fixture.resources, Set.of(ORIGIN), false).build();
        var api =
                new WorkbenchApi(
                        core.identity(),
                        core.directories(),
                        core.resources(),
                        core.consumers(),
                        List.of(route::handle),
                        core.models(),
                        core.externalAgents());
        try (var server = new PlatformServer(0, store, Map.of(), null, api)) {
            server.start();
            root = URI.create("http://127.0.0.1:" + server.port() + "/api/");
            String path = "knowledge-bases";
            send(request(path).GET(), 401);
            var captcha = send(request("auth/captcha").GET(), 200);
            post(
                    "auth/login/password",
                    Map.of(
                            "phone",
                            "19900000808",
                            "password",
                            "Controlled-package-test",
                            "challengeId",
                            captcha.path("challengeId").asText(),
                            "captcha",
                            "T3ST"));
            send(
                    HttpRequest.newBuilder(root.resolve(path))
                            .POST(HttpRequest.BodyPublishers.noBody()),
                    403);
            send(request(path).POST(HttpRequest.BodyPublishers.ofString("{}")), 400);
            var base = post(path, Map.of("name", "售后"));
            path += "/" + base.path("id").asText();
            String content = "七天内接受退货。\n";
            var doc =
                    post(
                            path + "/documents",
                            Map.of(
                                    "name",
                                    "规定 1.md",
                                    "contentBase64",
                                    Base64.getEncoder()
                                            .encodeToString(
                                                    content.getBytes(StandardCharsets.UTF_8))));
            var file = path + "/documents/" + doc.path("id").asText();
            var hit = post(path + "/search", Map.of("query", "退货")).at("/hits/0");
            assertEquals(doc.path("id"), hit.path("documentId"));
            assertEquals(hit.path("chunk"), send(request(file).GET(), 200).at("/chunks/0"));
            var download =
                    client.send(
                            request(file + "/original").GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, download.statusCode());
            assertArrayEquals(content.getBytes(StandardCharsets.UTF_8), download.body());
            assertTrue(
                    download.headers()
                            .firstValue("Content-Disposition")
                            .orElseThrow()
                            .endsWith("%201.md"));
            assertTrue(
                    send(request(file).header("Idempotency-Key", id()).DELETE(), 200)
                            .path("deleted")
                            .asBoolean());
            send(request(file + "/original").GET(), 404);
            String rawPath = path + "/documents";
            var raw =
                    send(
                            binary(rawPath, id(), BodyPublishers.ofString(content))
                                    .setHeader("X-Knowledge-Name", "info%201%2B.md"),
                            200);
            assertEquals("资料/售后+", raw.path("folder").asText());
            assertEquals("info 1+.md", raw.path("name").asText());
            if (Boolean.getBoolean("studio.knowledge.uploadBoundary")) verifyLimit(path);
            var draft = Map.of("profileRevision", "0", "retrieval", Map.of("bm25Min", 0.7));
            send(request(path + "/retrieval").POST(BodyPublishers.ofByteArray(JSON.writeValueAsBytes(draft))), 400);
            assertTrue(post(path + "/retrieval", draft).path("saved").asBoolean());
            assertEquals(0.7, post(path + "/search", Map.of("query", "退货")).at("/thresholds/bm25Min").asDouble());
        }
    }

    private HttpRequest.Builder binary(String path, String key, HttpRequest.BodyPublisher bytes) {
        return request(path)
                .header("Idempotency-Key", key)
                .setHeader("Content-Type", "application/octet-stream")
                .header(
                        "X-Knowledge-Name",
                        URLEncoder.encode("手册 1.docx", StandardCharsets.UTF_8).replace("+", "%20"))
                .header("X-Knowledge-Folder", URLEncoder.encode("资料/售后+", StandardCharsets.UTF_8))
                .POST(bytes);
    }

    private void verifyLimit(String path) throws Exception {
        byte[] full = KnowledgeDocument.atFileLimit();
        assertEquals(52_428_800, full.length);
        String key = id(), upload = path + "/documents";
        var ok = send(binary(upload, key, BodyPublishers.ofByteArray(full)), 200);
        assertEquals(full.length, ok.path("size").asInt());
        String file = upload + "/" + ok.path("id").asText();
        var hit = post(path + "/search", Map.of("query", "保留正文")).at("/hits/0");
        assertEquals(ok.path("id"), hit.path("documentId"));
        var download =
                client.send(
                        request(file + "/original").GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, download.statusCode());
        assertArrayEquals(full, download.body());

        var chunked =
                BodyPublishers.ofInputStream(
                        () ->
                                new SequenceInputStream(
                                        new ByteArrayInputStream(full),
                                        new ByteArrayInputStream(new byte[1])));
        send(binary(upload, id(), chunked), 413);
        // The legacy JSON request must be accepted at the boundary and replay the raw upload.
        byte[] encoded = Base64.getEncoder().encode(full);
        var json =
                BodyPublishers.concat(
                        BodyPublishers.ofString(
                                "{\"folder\":\"资料/售后+\",\"name\":\"手册"
                                    + " 1.docx\",\"contentBase64\":\""),
                        BodyPublishers.ofByteArray(encoded),
                        BodyPublishers.ofString("\"}"));
        assertEquals(ok, send(request(upload).header("Idempotency-Key", key).POST(json), 200));
        // 50 MiB + 1 has the same encoded length as 50 MiB, with no padding.
        assertEquals((byte) '=', encoded[encoded.length - 1]);
        encoded[encoded.length - 1] = 'A';
        send(request(upload).header("Idempotency-Key", id()).POST(json), 413);
    }
}
