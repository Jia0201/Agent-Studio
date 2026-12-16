package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Full speech run lifecycle with actual controlled HTTP audio/multipart and private archival. */
class ModelSpeechExecutionTest {
    @TempDir Path dir;
    ModelMediaExecutionTest media;
    ModelConversationsTest f;
    byte[] wav;
    AtomicInteger requests = new AtomicInteger();
    List<String> bodies = new CopyOnWriteArrayList<>();
    volatile String behavior = "ok";
    volatile CountDownLatch hold;

    @BeforeEach
    void setup() throws Exception {
        media = new ModelMediaExecutionTest();
        media.dir = dir;
        media.setup();
        f = media.f;
        wav = ModelSpeechProviderTest.wav();
        var config =
                (ObjectNode)
                        f.resources
                                .get(f.actor, "deployment", f.deployment)
                                .path("config")
                                .deepCopy();
        config.putObject("capabilities")
                .set("operations", node(List.of("chat", "image-edit", "tts", "asr")));
        ((ObjectNode) config.path("capabilities"))
                .put("vision", true)
                .set(
                        "parameters",
                        node(
                                List.of(
                                        "n",
                                        "size",
                                        "quality",
                                        "voice",
                                        "speed",
                                        "response_format",
                                        "language")));
        f.resources.deployment(f.actor, f.deployment, config);
        f.provider.createContext("/v1/audio/speech", this::respond);
        f.provider.createContext("/v1/audio/transcriptions", this::respond);
    }

    void respond(HttpExchange x) {
        requests.incrementAndGet();
        try {
            bodies.add(new String(x.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            if (hold != null) hold.await(5, TimeUnit.SECONDS);
            if (behavior.equals("error")) {
                x.sendResponseHeaders(429, -1);
                return;
            }
            if (x.getRequestURI().getPath().endsWith("/speech")) {
                byte[] bytes = behavior.equals("invalid") ? "bad audio".getBytes() : wav;
                x.getResponseHeaders().set("Content-Type", "audio/wav");
                x.sendResponseHeaders(200, bytes.length);
                x.getResponseBody().write(bytes);
            } else {
                var body = ModelConversations.object().put("text", "识别文本 controlled-test-secret");
                if (!behavior.equals("missing"))
                    body.putObject("usage").put("input_tokens", 0).put("audio_seconds", "0");
                String json = behavior.equals("truncated") ? "{\"text\":" : body.toString();
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.sendResponseHeaders(200, bytes.length);
                x.getResponseBody().write(bytes);
            }
        } catch (Exception ignored) {
        } finally {
            x.close();
        }
    }

    @AfterEach
    void stop() {
        if (hold != null) hold.countDown();
        if (media != null) media.stop();
    }

    ObjectNode input(String operation, boolean dual) throws Exception {
        var in = media.input(operation, dual);
        for (var variant : in.path("variants"))
            ((ObjectNode) variant)
                    .set(
                            "parameters",
                            node(
                                    operation.equals("tts")
                                            ? Map.of(
                                                    "voice",
                                                    "alloy",
                                                    "response_format",
                                                    "wav",
                                                    "speed",
                                                    1)
                                            : Map.of("language", "zh")));
        if (operation.equals("asr")) {
            var file =
                    media.assets.put(f.actor, media.session, null, "input.wav", "audio/wav", wav);
            in.putArray("attachments").add(file.path("id").asText());
        }
        return in;
    }

    JsonNode run(ObjectNode input) throws Exception {
        return f.done(f.models.submit(f.actor, input).get(0).path("id").asText());
    }

    void submitted() throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (requests.get() == 0 && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(requests.get() > 0);
    }

    @Test
    void ttsDualUsesActualAudioArchiveAndDoesNotInventDurationOrTokens() throws Exception {
        var input = input("tts", true);
        var submitted = f.models.submit(f.actor, input);
        for (var queued : submitted) {
            var done = f.done(queued.path("id").asText());
            assertEquals("succeeded", done.path("status").asText(), done.toString());
            assertEquals("ready", done.at("/result/assetStatus").asText());
            assertEquals("audio/wav", done.at("/artifacts/0/mime").asText());
            assertEquals("audios", done.at("/artifacts/0/category").asText());
            assertArrayEquals(
                    wav, media.assets.open(f.actor, done.at("/artifacts/0/id").asText()).bytes());
            assertTrue(done.at("/usage/audioSeconds").isNull());
            assertTrue(done.at("/usage/inputTokens").isNull());
            assertFalse(done.toString().contains(Base64.getEncoder().encodeToString(wav)));
            assertFalse(done.toString().contains("controlled-test-secret"));
        }
        assertEquals(2, requests.get());
        f.models.submit(f.actor, input);
        assertEquals(2, requests.get());
        for (String body : bodies) {
            var parsed = ConfigurationStore.JSON.readTree(body);
            assertEquals("wav", parsed.path("response_format").asText());
            assertEquals("controlled image", parsed.path("input").asText());
            assertFalse(parsed.has("messages"));
        }
    }

    @Test
    void asrUsesPinnedAudioMultipartAndPreservesZeroSeconds() throws Exception {
        var input = input("asr", false);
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
        var queued = f.models.submit(f.actor, input).get(0);
        media.assets.delete(f.actor, input.path("attachments").get(0).asText());
        release.countDown();
        var done = f.done(queued.path("id").asText());
        assertEquals("succeeded", done.path("status").asText(), done.toString());
        assertEquals("识别文本 [REDACTED]", done.path("text").asText());
        assertEquals("0", done.at("/usage/inputTokens").asText());
        assertEquals("0", done.at("/usage/audioSeconds").asText());
        assertTrue(done.path("artifacts").isEmpty());
        assertFalse(done.toString().contains("controlled-test-secret"));
        assertTrue(bodies.get(0).contains("name=\"file\"; filename=\"input.wav\""));
        assertTrue(bodies.get(0).contains(new String(wav, StandardCharsets.ISO_8859_1)));
    }

    @Test
    void ttsArchiveFailureCanRecoverWithoutGeneratingAgain() throws Exception {
        media.broken.set(true);
        var done = run(input("tts", false));
        assertEquals("succeeded", done.path("status").asText());
        assertEquals("AUDIO_ARCHIVE_FAILED", done.path("error").asText());
        media.broken.set(false);
        var restarted = media.assets();
        var recovered = restarted.generated.retry(f.actor, done.at("/artifacts/0/id").asText());
        assertEquals("ready", recovered.path("status").asText());
        assertEquals(1, requests.get());
        assertTrue(f.models.get(f.actor, done.path("id").asText()).path("error").isNull());
    }

    @Test
    void malformedAndTimeoutResponsesStayUnknownWithoutReplay() throws Exception {
        behavior = "invalid";
        var invalid = run(input("tts", false));
        assertEquals("submitting_unknown", invalid.path("status").asText());
        assertEquals(
                "MODEL_RETRY_UNSAFE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.models.retry(f.actor, invalid.path("id").asText()))
                        .getMessage());
        behavior = "truncated";
        assertEquals("submitting_unknown", run(input("asr", false)).path("status").asText());
        behavior = "error";
        assertEquals("MODEL_HTTP_429", run(input("tts", false)).path("error").asText());
        assertEquals(3, requests.get());
    }

    @Test
    void missingAsrUsageRemainsNullAndAudioCannotBecomeImageInput() throws Exception {
        behavior = "missing";
        assertTrue(run(input("asr", false)).path("usage").isNull());
        var speech = input("asr", false);
        var image = media.input("image-edit", false);
        image.set("attachments", speech.path("attachments"));
        assertEquals(
                "IMAGE_INPUT_REQUIRED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.models.submit(f.actor, image))
                        .getMessage());
        assertEquals(1, requests.get());
    }

    @Test
    void cancelAndOldEpochCannotAcceptLateSpeech() throws Exception {
        hold = new CountDownLatch(1);
        var queued = f.models.submit(f.actor, input("tts", false)).get(0);
        submitted();
        f.models.cancel(f.actor, queued.path("id").asText());
        hold.countDown();
        Thread.sleep(80);
        assertEquals(
                "cancelled",
                f.models.get(f.actor, queued.path("id").asText()).path("status").asText());
        assertTrue(media.assets.list(f.actor, media.session, null).isEmpty());
        hold = new CountDownLatch(1);
        requests.set(0);
        var next = f.models.submit(f.actor, input("tts", false)).get(0);
        submitted();
        try (var replacement = new ModelConversations(f.resources)) {
            replacement.recover();
            hold.countDown();
            Thread.sleep(80);
            assertEquals(
                    "submitting_unknown",
                    f.models.get(f.actor, next.path("id").asText()).path("status").asText());
            assertTrue(media.assets.list(f.actor, media.session, null).isEmpty());
        }
    }

    @Test
    void confirmedSpeechReceiptRecoveryDoesNotGenerateOrAutoArchive() throws Exception {
        hold = new CountDownLatch(1);
        var queued = f.models.submit(f.actor, input("tts", false)).get(0);
        submitted();
        var result =
                new ModelSpeechProvider.Result(
                        wav,
                        "audio/wav",
                        "speech.wav",
                        null,
                        null,
                        ModelConversations.object().put("mime", "audio/wav"));
        var receipt =
                media.assets.generated.stageSpeech(
                        f.models,
                        f.actor,
                        queued.path("id").asText(),
                        queued.path("attemptId").asText(),
                        queued.path("snapshot"),
                        result);
        try (var replacement = new ModelConversations(f.resources)) {
            replacement.recover();
            assertEquals(
                    "AUDIO_ARCHIVE_FAILED",
                    f.models.get(f.actor, queued.path("id").asText()).path("error").asText());
            assertTrue(media.blobs.isEmpty());
            media.assets.generated.retry(f.actor, receipt.at("/artifacts/0/id").asText());
            hold.countDown();
            Thread.sleep(80);
            assertEquals(
                    "ready",
                    f.models
                            .get(f.actor, queued.path("id").asText())
                            .at("/result/assetStatus")
                            .asText());
            assertEquals(1, requests.get());
        }
    }

    @Test
    void actualRunAndArtifactRoutesReturnPlayableBytesAndTerminalSse() throws Exception {
        String token = Passwords.token();
        f.db.tx(
                c -> {
                    long now = System.currentTimeMillis();
                    update(
                            c,
                            "INSERT INTO studio_auth_session_view"
                                    + " (token_hash,user_id,space_id,expires_at,last_seen,revoked)"
                                    + " VALUES (?,?,?,?,?,FALSE)",
                            Passwords.digest(token),
                            f.actor.userId(),
                            f.actor.spaceId(),
                            now + 86400000,
                            now);
                    return null;
                });
        var api =
                new WorkbenchFixture(
                        f.accounts, f.resources, Set.of("http://127.0.0.1:5173"), false);
        api.artifacts = new ArtifactApi(media.assets);
        try (var models = new ModelApi(f.resources, f.accounts);
                var server =
                        new PlatformServer(
                                0,
                                new ConfigurationStore(f.db.source),
                                Map.of(),
                                null,
                                api.build(models))) {
            models.models.setModelAssets(media.assets);
            server.start();
            String base = "http://127.0.0.1:" + server.port();
            var client = HttpClient.newHttpClient();
            var post =
                    HttpRequest.newBuilder(URI.create(base + "/api/runs"))
                            .timeout(Duration.ofSeconds(10))
                            .header("Cookie", "studio_session=" + token)
                            .header("Origin", "http://127.0.0.1:5173")
                            .header("X-Studio-Request", "1")
                            .header("Content-Type", "application/json")
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            input("tts", false).toString()))
                            .build();
            var submitted = client.send(post, HttpResponse.BodyHandlers.ofString());
            assertEquals(202, submitted.statusCode(), submitted.body());
            String id =
                    ConfigurationStore.JSON.readTree(submitted.body()).get(0).path("id").asText();
            var events =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/runs/" + id + "/events"))
                                    .timeout(Duration.ofSeconds(10))
                                    .header("Cookie", "studio_session=" + token)
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, events.statusCode());
            assertTrue(events.body().contains("succeeded"));
            var view = models.models.get(f.actor, id);
            String artifact = view.at("/artifacts/0/id").asText();
            var bytes =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/artifacts/" + artifact))
                                    .header("Cookie", "studio_session=" + token)
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, bytes.statusCode());
            assertEquals("audio/wav", bytes.headers().firstValue("Content-Type").orElse(""));
            assertArrayEquals(wav, bytes.body());
            assertEquals(
                    401,
                    client.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(base + "/api/artifacts/" + artifact))
                                            .GET()
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString())
                            .statusCode());
        }
    }
}
