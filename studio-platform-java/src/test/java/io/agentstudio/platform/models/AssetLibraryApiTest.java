package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchApi;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.*;

class AssetLibraryApiTest {
    final ModelAssetsTest files = new ModelAssetsTest();
    ModelConversationsTest fixture;
    PlatformServer server;
    HttpClient client;
    String url;
    String cookie;
    ObjectNode pin;
    String query;

    @BeforeEach
    void setup() throws Exception {
        files.setup();
        fixture = files.fixture;
        String token = Passwords.token();
        cookie = "studio_session=" + token;
        fixture.db.tx(c -> {
            long now = System.currentTimeMillis();
            update(c, """
                    INSERT INTO studio_auth_session_view
                    (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)
                    """, Passwords.digest(token), fixture.actor.userId(), fixture.actor.spaceId(),
                    now + 600000, now);
            return null;
        });
        var config = new PlatformConfiguration(Map.of(
                "STUDIO_ASSET_OCR_NODE", System.getProperty("studio.test.ocr.node", ""),
                "STUDIO_ASSET_OCR_MODULES", System.getProperty("studio.test.ocr.modules", "")));
        var api = new AssetLibraryApi(fixture.models, config);
        var base = new WorkbenchFixture(fixture.accounts, fixture.resources,
                Set.of("http://127.0.0.1:5173"), false).build();
        var workbench = new WorkbenchApi(base.identity(), base.directories(), base.resources(),
                base.consumers(), java.util.List.of(api::handle), null, null);
        server = new PlatformServer(0, new ConfigurationStore(fixture.db.source), Map.of(), null, workbench);
        server.start();
        url = "http://127.0.0.1:" + server.port() + "/api/asset-library";
        client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
        select(files.upload());
    }

    @Test
    void libraryReturnsTwelveByDefaultAndContinuesAfterOneHundredAssets() throws Exception {
        for (int i = 0; i < 100; i++) files.upload();
        var first = send(get(""), 200);
        assertEquals(12, first.path("items").size());
        assertEquals(first, send(get("?limit=12"), 200));
        var full = send(get("?limit=100"), 200);
        assertEquals(100, full.path("items").size());
        var next = send(get("?limit=100&cursor=" + full.get("nextCursor").asText()), 200);
        assertEquals(1, next.path("items").size());
        for (var item : full.path("items")) assertNotEquals(item.get("id"), next.at("/items/0/id"));
        assertTrue(next.path("nextCursor").isNull());
        send(get("?limit=101"), 400);
    }

    private void select(JsonNode metadata) {
        pin = ((ObjectNode) metadata).retain("id", "versionId", "revision", "sessionId", "sha256");
        query = "/" + pin.get("id").asText() + "/analyses?versionId=" + pin.get("versionId").asText();
    }

    @AfterEach
    void close() {
        if (server != null) server.close();
        files.stop();
    }

    private HttpRequest.Builder get(String suffix) {
        return HttpRequest.newBuilder(URI.create(url + suffix)).header("Cookie", cookie);
    }

    private JsonNode send(HttpRequest.Builder request, int status) throws Exception {
        var answer = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, answer.statusCode());
        return JSON.readTree(answer.body());
    }

    private JsonNode post(String suffix, JsonNode input, int status) throws Exception {
        return send(get(suffix).header("Origin", "http://127.0.0.1:5173")
                .header("X-Studio-Request", "1").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(input.toString())), status);
    }

    private ObjectNode request(String mode) {
        var body = JSON.createObjectNode().put("requestId", id()).put("mode", mode);
        if (!mode.equals("ocr")) body.put("deploymentId", fixture.deployment).put("prompt", "describe this");
        body.set("pin", pin);
        return body;
    }

    private JsonNode waitFor(ObjectNode input) throws Exception {
        long until = System.nanoTime() + 75_000_000_000L;
        do {
            var item = send(get(query + "&requestId=" + input.get("requestId").asText()), 200);
            if (!AnalysisLedger.active(item, "ocr") && !AnalysisLedger.active(item, "vision")) return item;
            Thread.sleep(120);
        } while (System.nanoTime() < until);
        return fail("Analysis did not finish");
    }

    private void enableVision() throws Exception {
        ObjectNode config = fixture.resources.get(fixture.actor, "deployment", fixture.deployment)
                .path("config").deepCopy();
        ((ObjectNode) config.get("capabilities")).put("vision", true);
        fixture.resources.deployment(fixture.actor, fixture.deployment, config);
    }

    @Test
    void contractExamplesAndPrivateDownload() throws Exception {
        var codec = new ContractValidator(AssetAnalysisService.SCHEMA);
        var fixturePath = Path.of("../studio-contracts/fixtures/asset-analysis-v1.json");
        var examples = JSON.readTree(Files.readString(fixturePath));
        for (var example : examples.get("valid")) assertTrue(codec.valid(example));
        for (var example : examples.get("invalid")) {
            assertFalse(codec.valid(example));
            post("/analyses", example, 400);
        }
        var page = send(get(""), 200);
        assertEquals(pin.get("id"), page.at("/items/0/id"));
        assertFalse(page.toString().contains("objectKey"));
        String content = query.replace("/analyses?", "/content?");
        assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(url + content)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        var range = client.send(get(content + "&download=1").header("Range", "bytes=0-7").build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, range.statusCode());
        assertEquals(8, range.body().length);
        assertTrue(range.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment"));
        assertEquals("private, no-store", range.headers().firstValue("Cache-Control").orElseThrow());
        send(get(content.replace(pin.get("versionId").textValue(), id())), 409);
        send(get(content + "&url=bad"), 400);
        send(get(content).header("Range", "bytes=1000-"), 416);
        assertEquals(0, fixture.requests.get());
        post("/delete", pin, 200);
        post("/delete", pin, 200);
        send(get(content), 404);
        send(get(query), 404);
        post("/analyses", request("ocr"), 404);
    }

    @Test
    void checksAssetBeforeDispatchAndNeverFallsBackToText() throws Exception {
        var body = request("vision");
        ((ObjectNode) body.get("pin")).put("sha256", "0".repeat(64));
        post("/analyses", body, 409);
        select(files.upload());
        var unsupported = request("vision");
        post("/analyses", unsupported, 202);
        assertEquals("MODEL_VISION_UNSUPPORTED", waitFor(unsupported).at("/vision/error").asText());
        assertEquals(0, fixture.requests.get());
        assertEquals(1, send(get(query), 200).get("items").size());
    }

    @Test
    void cancellationWinsAgainstLateModelAndRetryDoesNotReissue() throws Exception {
        enableVision();
        fixture.release = new CountDownLatch(1);
        var request = request("vision");
        var cancel = request.deepCopy().retain("pin", "requestId");
        post("/analyses", request, 202);
        for (int i = 0; i < 200 && fixture.requests.get() == 0; i++) Thread.sleep(50);
        assertEquals(1, fixture.requests.get());
        assertEquals("cancelled", post("/cancel", cancel, 200).at("/vision/status").asText());
        fixture.release.countDown();
        post("/analyses", request, 202);
        assertEquals("cancelled", waitFor(request).at("/vision/status").asText());
        assertEquals(1, fixture.requests.get());
        post("/analyses", request.deepCopy().put("prompt", "different"), 409);
    }

    @Test
    void combinedRecognitionWithRealLocalWorkerAndControlledVision() throws Exception {
        Assumptions.assumeTrue(System.getProperty("studio.test.ocr.modules") != null);
        enableVision();
        var page = new BufferedImage(960, 260, BufferedImage.TYPE_INT_RGB);
        var g = page.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 960, 260);
            g.setColor(Color.BLACK);
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 92));
            g.drawString("STUDIO 2026", 80, 160);
        } finally {
            g.dispose();
        }
        var raw = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(page, "png", raw);
        select(files.assets.put(fixture.actor, files.session, null, "sample.png", "image/png", raw.toByteArray()));
        var request = request("both");
        post("/analyses", request, 202);
        var complete = waitFor(request);
        assertEquals("succeeded", complete.at("/ocr/status").asText());
        assertTrue(complete.at("/ocr/text").asText().contains("2026"));
        assertEquals("hello", complete.at("/vision/text").asText());
        assertEquals(1, fixture.requests.get());
        var history = send(get(query), 200);
        assertEquals(complete, history.at("/items/0"));
        assertFalse(history.toString().contains("data:image"));
        assertFalse(history.toString().contains(fixture.base));
        assertFalse(history.toString().contains("objectKey"));
        var local = request("ocr");
        post("/analyses", local, 202);
        assertTrue(waitFor(local).at("/ocr/text").asText().contains("2026"));
        assertEquals(1, fixture.requests.get());
        assertEquals(2, send(get(query), 200).get("items").size());
    }
}
