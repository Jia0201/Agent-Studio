package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Real loopback HTTP generation/multipart/asset reads; H2 and explicit in-memory object storage.
 */
class ModelMediaExecutionTest {
    @TempDir Path dir;
    ModelConversationsTest f;
    ModelAssets assets;
    String session;
    byte[] png;
    Map<String, byte[]> blobs = new ConcurrentHashMap<>();
    AtomicBoolean broken = new AtomicBoolean();
    AtomicInteger generations = new AtomicInteger(), downloads = new AtomicInteger();
    List<String> requests = new CopyOnWriteArrayList<>();
    volatile String behavior = "base64";
    volatile CountDownLatch hold;
    volatile String downloadAuthorization;

    @BeforeEach
    void setup() throws Exception {
        f = new ModelConversationsTest();
        f.setup();
        png = ModelAssetsTest.png();
        assets = assets();
        f.models.setModelAssets(assets);
        session =
                node(f.models.assetSession(f.actor, node(Map.of("kind", "experiment"))))
                        .path("id")
                        .asText();
        var config =
                (ObjectNode)
                        f.resources
                                .get(f.actor, "deployment", f.deployment)
                                .path("config")
                                .deepCopy();
        config.putObject("capabilities")
                .set("operations", node(List.of("chat", "image", "image-edit")));
        ((ObjectNode) config.path("capabilities"))
                .set("parameters", node(List.of("size", "n", "quality")));
        f.resources.deployment(f.actor, f.deployment, config);
        f.provider.createContext("/v1/images/generations", this::generate);
        f.provider.createContext("/v1/images/edits", this::generate);
        f.provider.createContext(
                "/v1/image-output",
                x -> {
                    downloads.incrementAndGet();
                    downloadAuthorization = x.getRequestHeaders().getFirst("Authorization");
                    try {
                        if (behavior.equals("redirect")) {
                            x.getResponseHeaders()
                                    .set("Location", f.base + "/v1/should-not-follow");
                            x.sendResponseHeaders(302, -1);
                        } else {
                            x.getResponseHeaders()
                                    .set(
                                            "Content-Type",
                                            behavior.equals("mime") ? "image/jpeg" : "image/png");
                            x.sendResponseHeaders(200, png.length);
                            x.getResponseBody().write(png);
                        }
                    } finally {
                        x.close();
                    }
                });
    }

    ModelAssets assets() {
        return new ModelAssets(
                f.resources,
                new ModelAssets.Blobs() {
                    public void put(String key, byte[] bytes, String mime) {
                        if (broken.get())
                            throw new IllegalStateException("controlled archive unavailable");
                        blobs.put(key, bytes.clone());
                    }

                    public byte[] get(String key) {
                        return blobs.get(key);
                    }
                },
                4 * 1024 * 1024,
                32 * 1024 * 1024,
                dir.resolve("spool"));
    }

    void generate(HttpExchange x) {
        generations.incrementAndGet();
        try {
            requests.add(
                    new String(x.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            if (hold != null) hold.await(5, TimeUnit.SECONDS);
            if (behavior.equals("error")) {
                x.sendResponseHeaders(429, -1);
                return;
            }
            String body;
            if (behavior.equals("truncated")) body = "{\"data\":[";
            else {
                var response = ModelConversations.object();
                var image = response.putArray("data").addObject();
                if (Set.of("url", "mime", "redirect").contains(behavior))
                    image.put("url", f.base + "/image-output");
                else if (behavior.equals("private"))
                    image.put("url", "http://127.0.0.1:9/forbidden");
                else if (behavior.equals("invalid"))
                    image.put(
                            "b64_json",
                            Base64.getEncoder().encodeToString("not an image".getBytes()));
                else image.put("b64_json", Base64.getEncoder().encodeToString(png));
                if (!behavior.equals("no-usage"))
                    response.putObject("usage")
                            .put("input_tokens", 0)
                            .put("output_tokens", 3)
                            .put("total_tokens", 3)
                            .put("access_token", "controlled-test-secret");
                body = response.toString();
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, bytes.length);
            x.getResponseBody().write(bytes);
        } catch (Exception ignored) {
        } finally {
            x.close();
        }
    }

    @AfterEach
    void stop() {
        if (hold != null) hold.countDown();
        if (f != null) f.stop();
    }

    ObjectNode input(String operation, boolean dual) {
        var b =
                ModelConversations.object()
                        .put("idempotencyKey", id())
                        .put("mode", "experiment")
                        .put("operation", operation)
                        .put("input", "controlled image")
                        .put("assetSessionId", session);
        var variants = b.putArray("variants");
        variants.addObject()
                .put("side", "A")
                .put("deploymentId", f.deployment)
                .set("parameters", node(Map.of("n", 1, "size", "1024x1024", "quality", "low")));
        if (dual) variants.add(variants.get(0).deepCopy());
        if (dual) ((ObjectNode) variants.get(1)).put("side", "B");
        return b;
    }

    JsonNode run(ObjectNode input) throws Exception {
        return f.done(f.models.submit(f.actor, input).get(0).path("id").asText());
    }

    void awaitSubmitted() throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (generations.get() == 0 && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(generations.get() > 0);
    }

    @Test
    void base64DualFixedParametersScopedBytesAndIdempotency() throws Exception {
        var input = input("image", true);
        var submitted = f.models.submit(f.actor, input);
        for (var queued : submitted) {
            var done = f.done(queued.path("id").asText());
            assertEquals("succeeded", done.path("status").asText(), done.toString());
            assertEquals("ready", done.at("/result/assetStatus").asText());
            assertEquals("0", done.at("/usage/inputTokens").asText());
            assertEquals("1", done.at("/usage/images").asText());
            var artifact = done.path("artifacts").get(0);
            assertEquals(done.path("attemptId"), artifact.path("attemptId"));
            assertEquals(done.path("id"), artifact.path("runId"));
            assertArrayEquals(png, assets.open(f.actor, artifact.path("id").asText()).bytes());
            assertFalse(done.toString().contains("controlled-test-secret"));
            assertFalse(done.toString().contains(Base64.getEncoder().encodeToString(png)));
            assertFalse(done.toString().contains("spoolKey"));
        }
        assertEquals(2, generations.get());
        f.models.submit(f.actor, input);
        assertEquals(2, generations.get());
        for (String body : requests) {
            assertEquals(1, ConfigurationStore.JSON.readTree(body).path("n").asInt());
            assertEquals("low", ConfigurationStore.JSON.readTree(body).path("quality").asText());
        }
        try (var files = Files.list(dir.resolve("spool"))) {
            assertEquals(0, files.count());
        }
        var alien =
                new Accounts.Actor(
                        "other",
                        f.actor.spaceId(),
                        f.actor.tenantId(),
                        "member",
                        "member",
                        false,
                        "",
                        "Other",
                        "",
                        "Space");
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        assets.open(
                                alien,
                                f.done(submitted.get(0).path("id").asText())
                                        .at("/artifacts/0/id")
                                        .asText()));
    }

    @Test
    void multipartUsesPinnedInputEvenAfterSoftDeletion() throws Exception {
        var upload = assets.put(f.actor, session, null, "input.png", "image/png", png);
        var input = input("image-edit", false);
        input.putArray("attachments").add(upload.path("id").asText());
        var ready = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        for (int i = 0; i < 4; i++)
            f.models.executor.execute(
                    () -> {
                        ready.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
        assertTrue(ready.await(2, TimeUnit.SECONDS));
        var submitted = f.models.submit(f.actor, input).get(0);
        assets.delete(f.actor, upload.path("id").asText());
        release.countDown();
        var done = f.done(submitted.path("id").asText());
        assertEquals("succeeded", done.path("status").asText(), done.toString());
        assertTrue(requests.get(0).contains("name=\"image[]\""));
        assertTrue(requests.get(0).contains("filename=\"input.png\""));
        assertTrue(requests.get(0).contains(new String(png, StandardCharsets.ISO_8859_1)));
        assertFalse(done.toString().contains(Base64.getEncoder().encodeToString(png)));
        assertEquals(upload.path("sha256"), done.at("/snapshot/assetPins/0/sha256"));
    }

    @Test
    void archiveFailureSurvivesObjectRestartAndRetryDoesNotGenerate() throws Exception {
        broken.set(true);
        var done = run(input("image", false));
        assertEquals("succeeded", done.path("status").asText());
        assertEquals("IMAGE_ARCHIVE_FAILED", done.path("error").asText());
        var image = done.path("artifacts").get(0);
        assertEquals("archive_failed", image.path("status").asText());
        var privateImage =
                f.db.read(c -> assets.record(c, f.actor, image.path("id").asText(), null, false));
        Path spool = assets.generated.path(privateImage.path("spoolKey").asText());
        assertEquals(
                "rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(spool)));
        assertEquals(
                "rwx------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(spool.getParent())));
        assertFalse(
                new String(Files.readAllBytes(spool), StandardCharsets.ISO_8859_1)
                        .contains(Base64.getEncoder().encodeToString(png)));
        broken.set(false);
        var restarted = assets();
        assertEquals(
                "ready",
                restarted
                        .generated
                        .retry(f.actor, image.path("id").asText())
                        .path("status")
                        .asText());
        assertEquals(1, generations.get());
        assertFalse(Files.exists(spool));
        assertEquals(
                "ready",
                f.models.get(f.actor, done.path("id").asText()).at("/result/assetStatus").asText());
    }

    @Test
    void urlFetchHasNoCredentialAndFailedArchiveRetriesOriginalDownloadedBytes() throws Exception {
        behavior = "url";
        broken.set(true);
        var done = run(input("image", false));
        assertEquals("succeeded", done.path("status").asText());
        assertEquals(1, downloads.get());
        assertNull(downloadAuthorization);
        assertFalse(done.toString().contains("image-output"));
        String artifact = done.at("/artifacts/0/id").asText();
        broken.set(false);
        assertEquals("ready", assets.generated.retry(f.actor, artifact).path("status").asText());
        assertEquals(1, downloads.get());
        assertEquals(1, generations.get());
        assertArrayEquals(png, assets.open(f.actor, artifact).bytes());
    }

    @Test
    void unknownResponseDoesNotRepeatGenerationAndExplicitRunRetryIsRejected() throws Exception {
        behavior = "truncated";
        var done = run(input("image", false));
        assertEquals("submitting_unknown", done.path("status").asText());
        assertEquals("MODEL_IMAGE_RESULT_UNKNOWN", done.path("error").asText());
        assertEquals(
                "MODEL_RETRY_UNSAFE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.models.retry(f.actor, done.path("id").asText()))
                        .getMessage());
        assertEquals(1, generations.get());
    }

    @Test
    void cancellationAndOldEpochCannotPublishLateResult() throws Exception {
        hold = new CountDownLatch(1);
        var queued = f.models.submit(f.actor, input("image", false)).get(0);
        awaitSubmitted();
        f.models.cancel(f.actor, queued.path("id").asText());
        hold.countDown();
        Thread.sleep(80);
        assertEquals(
                "cancelled",
                f.models.get(f.actor, queued.path("id").asText()).path("status").asText());
        assertTrue(assets.list(f.actor, session, null).isEmpty());
        var result =
                new ModelMediaProvider.Result(
                        List.of(
                                new ModelMediaProvider.ImageSource(
                                        "base64", Base64.getEncoder().encodeToString(png))),
                        null,
                        ModelConversations.object().put("images", 1));
        assertNull(
                assets.generated.stage(
                        f.models,
                        f.actor,
                        queued.path("id").asText(),
                        queued.path("attemptId").asText(),
                        queued.path("snapshot"),
                        result));
        assertTrue(assets.list(f.actor, session, null).isEmpty());
    }

    @Test
    void foreignEpochFencesPendingGenerationWithoutReplay() throws Exception {
        hold = new CountDownLatch(1);
        var queued = f.models.submit(f.actor, input("image", false)).get(0);
        awaitSubmitted();
        try (var replacement = new ModelConversations(f.resources)) {
            replacement.recover();
            hold.countDown();
            Thread.sleep(80);
            assertEquals(
                    "submitting_unknown",
                    f.models.get(f.actor, queued.path("id").asText()).path("status").asText());
            assertTrue(assets.list(f.actor, session, null).isEmpty());
            assertEquals(1, generations.get());
        }
    }

    @Test
    void mimeMismatchRedirectAndPrivateSourceNeverProduceReadyArtifacts() throws Exception {
        for (String mode : List.of("mime", "redirect", "private")) {
            behavior = mode;
            var done = run(input("image", false));
            if (mode.equals("private")) {
                assertEquals("failed", done.path("status").asText());
                assertEquals("IMAGE_SOURCE_URL_DENIED", done.path("error").asText());
            } else {
                assertEquals("succeeded", done.path("status").asText());
                assertEquals("archive_failed", done.at("/artifacts/0/status").asText());
            }
        }
        assertEquals(2, downloads.get());
        assertEquals(3, generations.get());
    }

    @Test
    void invalidImageHttpErrorAndMissingUsageAreExplicit() throws Exception {
        behavior = "invalid";
        assertEquals("failed", run(input("image", false)).path("status").asText());
        behavior = "error";
        assertEquals("MODEL_HTTP_429", run(input("image", false)).path("error").asText());
        behavior = "no-usage";
        var done = run(input("image", false));
        assertEquals("succeeded", done.path("status").asText());
        assertTrue(done.at("/usage/inputTokens").isNull());
        assertEquals("unknown", done.at("/usage/totalSource").asText());
    }

    @Test
    void corruptedAndMissingSpoolCannotRegenerate() throws Exception {
        broken.set(true);
        var done = run(input("image", false));
        String artifact = done.at("/artifacts/0/id").asText();
        var privateImage = f.db.read(c -> assets.record(c, f.actor, artifact, null, false));
        var file = assets.generated.path(privateImage.path("spoolKey").asText());
        Files.writeString(file, "tampered");
        broken.set(false);
        assertEquals(
                "ASSET_SPOOL_INVALID",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> assets.generated.retry(f.actor, artifact))
                        .getMessage());
        Files.delete(file);
        assertEquals(
                "ASSET_SPOOL_UNAVAILABLE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> assets.generated.retry(f.actor, artifact))
                        .getMessage());
        assertEquals(1, generations.get());
    }

    @Test
    void imageInputsAndAbsentSpoolFailBeforeGeneration() throws Exception {
        var edit = input("image-edit", false);
        assertEquals(
                "IMAGE_INPUT_REQUIRED",
                assertThrows(ConfigurationStore.Failure.class, () -> f.models.submit(f.actor, edit))
                        .getMessage());
        final var wrong = input("image", false);
        wrong.put("mode", "conversation");
        assertEquals(
                "IMAGE_EXPERIMENT_REQUIRED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.models.submit(f.actor, wrong))
                        .getMessage());
        f.models.setModelAssets(
                new ModelAssets(f.resources, assets.blobs, assets.maxBytes, assets.quotaBytes));
        assertEquals(
                "GENERATED_ASSET_STORE_UNAVAILABLE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.models.submit(f.actor, input("image", false)))
                        .getMessage());
        assertEquals(0, generations.get());
    }

    @Test
    void confirmedReceiptRecoveryOnlyRestoresStatusAndExplicitArchiveUsesOriginal()
            throws Exception {
        hold = new CountDownLatch(1);
        var queued = f.models.submit(f.actor, input("image", false)).get(0);
        awaitSubmitted();
        var result =
                new ModelMediaProvider.Result(
                        List.of(
                                new ModelMediaProvider.ImageSource(
                                        "base64", Base64.getEncoder().encodeToString(png))),
                        null,
                        ModelConversations.object().put("images", 1));
        var receipt =
                assets.generated.stage(
                        f.models,
                        f.actor,
                        queued.path("id").asText(),
                        queued.path("attemptId").asText(),
                        queued.path("snapshot"),
                        result);
        assertNotNull(receipt);
        try (var replacement = new ModelConversations(f.resources)) {
            replacement.recover();
            assertEquals(
                    "succeeded",
                    f.models.get(f.actor, queued.path("id").asText()).path("status").asText());
            assertEquals(
                    "IMAGE_ARCHIVE_FAILED",
                    f.models.get(f.actor, queued.path("id").asText()).path("error").asText());
            assertTrue(blobs.isEmpty());
            assertEquals(
                    "ready",
                    assets.generated
                            .retry(f.actor, receipt.at("/artifacts/0/id").asText())
                            .path("status")
                            .asText());
            assertEquals(1, generations.get());
            hold.countDown();
            Thread.sleep(80);
            assertEquals(
                    "ready",
                    f.models
                            .get(f.actor, queued.path("id").asText())
                            .at("/result/assetStatus")
                            .asText());
        }
    }

    @Test
    void responseDimensionsAndConfiguredByteLimitAreEnforced() throws Exception {
        var enormous = png.clone();
        var dimensions = java.nio.ByteBuffer.wrap(enormous);
        dimensions.putInt(16, 50000);
        dimensions.putInt(20, 50000);
        var crc = new java.util.zip.CRC32();
        crc.update(enormous, 12, 17);
        dimensions.putInt(29, (int) crc.getValue());
        assertEquals(
                "IMAGE_DIMENSIONS_EXCEEDED",
                assertThrows(ConfigurationStore.Failure.class, () -> ModelAssets.image(enormous))
                        .getMessage());
        var image =
                new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "jpeg", bytes);
        assertEquals("image/jpeg", ModelAssets.image(bytes.toByteArray()).mime());
    }

    @Test
    void responseTimeoutBecomesUnknownAndCannotReplay() throws Exception {
        var config =
                (ObjectNode)
                        f.resources
                                .get(f.actor, "deployment", f.deployment)
                                .path("config")
                                .deepCopy();
        config.putObject("endpointConfig")
                .putObject("image")
                .put("adapter", "openai")
                .put("addressMode", "inherit")
                .put("timeoutMs", 1000);
        f.resources.deployment(f.actor, f.deployment, config);
        hold = new CountDownLatch(1);
        var done = run(input("image", false));
        assertEquals("submitting_unknown", done.path("status").asText());
        assertEquals(1, generations.get());
        assertEquals(
                "MODEL_RETRY_UNSAFE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.models.retry(f.actor, done.path("id").asText()))
                        .getMessage());
    }
}
