package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sound.sampled.*;

/**
 * Local controlled HTTP only: actual binary audio and multipart, no vendor traffic or resident
 * services.
 */
class ModelSpeechProviderTest {
    HttpServer upstream;
    ExecutorService executor;
    Resources resources;
    String base;
    final AtomicInteger requests = new AtomicInteger();
    volatile byte[] received, response;
    volatile String requestType, requestAuth, mime = "audio/wav";
    volatile int status = 200;
    volatile boolean closeWithoutResponse;
    volatile long delay;
    static final String SECRET = "controlled-speech-secret";

    @BeforeEach
    void setup() throws Exception {
        response = wav();
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        upstream.setExecutor(executor);
        upstream.createContext(
                "/",
                exchange -> {
                    requests.incrementAndGet();
                    received = exchange.getRequestBody().readAllBytes();
                    requestType = exchange.getRequestHeaders().getFirst("Content-Type");
                    requestAuth = exchange.getRequestHeaders().getFirst("Authorization");
                    try {
                        if (delay > 0) Thread.sleep(delay);
                        if (closeWithoutResponse) return;
                        exchange.getResponseHeaders().set("Content-Type", mime);
                        if (status == 302)
                            exchange.getResponseHeaders()
                                    .set("Location", "http://127.0.0.1:1/forbidden");
                        exchange.sendResponseHeaders(status, response.length);
                        for (int offset = 0; offset < response.length; offset += 8192)
                            exchange.getResponseBody()
                                    .write(
                                            response,
                                            offset,
                                            Math.min(8192, response.length - offset));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                });
        upstream.start();
        base = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
        resources = new Resources(null, new byte[32], Set.of(base));
    }

    @AfterEach
    void cleanup() throws Exception {
        if (upstream != null) upstream.stop(0);
        if (executor != null) {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    static byte[] wav() throws Exception {
        byte[] pcm = new byte[160];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (byte) (i % 16);
        var bytes = new ByteArrayOutputStream();
        try (var audio =
                new AudioInputStream(
                        new ByteArrayInputStream(pcm),
                        new AudioFormat(8000, 16, 1, true, false),
                        pcm.length / 2)) {
            AudioSystem.write(audio, AudioFileFormat.Type.WAVE, bytes);
        }
        return bytes.toByteArray();
    }

    ObjectNode snapshot(String op) {
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("operation", op)
                        .put("model", "controlled-speech")
                        .put("input", "你好")
                        .put("baseUrl", base);
        out.putObject("endpoint")
                .put("adapter", "openai")
                .put(
                        "requestUrl",
                        base + (op.equals("tts") ? "/audio/speech" : "/audio/transcriptions"))
                .put("timeoutMs", 3000);
        var parameters = out.putObject("parameters");
        if (op.equals("tts")) parameters.put("response_format", "wav");
        else parameters.put("temperature", 0).put("language", "zh");
        var pins = out.putArray("assetPins");
        if (op.equals("asr"))
            pins.addObject()
                    .put("id", UUID.randomUUID().toString())
                    .put("revision", 1)
                    .put("sha256", "controlled-content-hash")
                    .put("mime", "audio/wav")
                    .put("size", 204);
        return out;
    }

    ModelSpeechProvider.Result execute(ObjectNode fixed) throws Exception {
        return ModelSpeechProvider.execute(
                resources,
                fixed,
                SECRET,
                pin -> new ModelSpeechProvider.AudioInput(wav(), "audio/wav", "input.wav"),
                call -> {});
    }

    void jsonResponse(String json) {
        response = json.getBytes(StandardCharsets.UTF_8);
        mime = "application/json";
    }

    @Test
    void ttsPostsFixedJsonAndReturnsActualBinaryAudioWithoutInventedUsage() throws Exception {
        var fixed = snapshot("tts");
        fixed.withObject("parameters").put("speed", 0.25);
        var result = execute(fixed);
        assertEquals(1, requests.get());
        assertEquals("Bearer " + SECRET, requestAuth);
        assertEquals("application/json; charset=utf-8", requestType);
        var sent = ConfigurationStore.JSON.readTree(received);
        assertEquals("controlled-speech", sent.path("model").asText());
        assertEquals("你好", sent.path("input").asText());
        assertEquals("alloy", sent.path("voice").asText());
        assertEquals(0.25, sent.path("speed").asDouble());
        assertArrayEquals(wav(), result.audio());
        assertEquals("audio/wav", result.mime());
        assertEquals("speech.wav", result.name());
        assertNull(result.usage());
        assertNull(result.text());
        assertFalse(result.evidence().toString().contains(SECRET));
    }

    @Test
    void asrPostsActualAuthorizedPinAsMultipartAndPreservesZeroUsage() throws Exception {
        jsonResponse(
                "{\"text\":\"测试转写\",\"duration\":0,\"usage\":{\"input_tokens\":0,\"output_tokens\":0,\"total_tokens\":0,\"seconds\":0}}");
        var fixed = snapshot("asr");
        var loads = new AtomicInteger();
        var result =
                ModelSpeechProvider.execute(
                        resources,
                        fixed,
                        SECRET,
                        pin -> {
                            loads.incrementAndGet();
                            assertEquals(fixed.at("/assetPins/0"), pin);
                            return new ModelSpeechProvider.AudioInput(
                                    wav(), "audio/x-wav", "recording.wav");
                        },
                        call -> {});
        assertEquals(1, loads.get());
        assertTrue(requestType.startsWith("multipart/form-data; boundary="));
        String form = new String(received, StandardCharsets.ISO_8859_1);
        assertTrue(form.contains("name=\"file\"; filename=\"recording.wav\""));
        assertTrue(form.contains("Content-Type: audio/wav"));
        assertTrue(form.contains(new String(wav(), StandardCharsets.ISO_8859_1)));
        assertTrue(
                java.util.regex.Pattern.compile(
                                "name=\"temperature\"\r\n(?:[^\r\n]+\r\n)*\r\n0\r\n")
                        .matcher(form)
                        .find(),
                "zero temperature must be present as a multipart field");
        assertEquals("测试转写", result.text());
        assertEquals(0, result.usage().path("total_tokens").asInt(-1));
        assertEquals(0, result.usage().path("seconds").asInt(-1));
        assertNull(result.audio());
    }

    @Test
    void missingUsageStaysMissingAndSecretEchoIsNotReturned() throws Exception {
        jsonResponse(
                "{\"text\":\"echo "
                        + SECRET
                        + "\",\"language\":\""
                        + SECRET
                        + "\",\"debug\":\""
                        + SECRET
                        + "\"}");
        var result = execute(snapshot("asr"));
        assertNull(result.usage());
        assertEquals("echo [REDACTED]", result.text());
        assertFalse(result.evidence().toString().contains(SECRET));
        assertFalse(result.evidence().has("debug"));
    }

    @Test
    void redirectedAndRejectedRequestsAreNotReplayed() throws Exception {
        status = 302;
        assertEquals(
                "MODEL_HTTP_302",
                assertThrows(ConfigurationStore.Failure.class, () -> execute(snapshot("tts")))
                        .getMessage());
        assertEquals(1, requests.get());
        status = 429;
        assertEquals(
                "MODEL_HTTP_429",
                assertThrows(ConfigurationStore.Failure.class, () -> execute(snapshot("tts")))
                        .getMessage());
        assertEquals(2, requests.get());
    }

    @Test
    void disconnectAfterReceivingBodyLeavesUnknownAndNeverRetries() throws Exception {
        closeWithoutResponse = true;
        var failure =
                assertThrows(
                        ModelSpeechProvider.SpeechUnknownException.class,
                        () -> execute(snapshot("tts")));
        assertEquals("MODEL_SPEECH_RESULT_UNKNOWN", failure.getMessage());
        assertEquals(1, requests.get());
        assertNotNull(received);
    }

    @Test
    void timeoutLeavesUnknownAndNeverRetries() throws Exception {
        delay = 2000;
        var fixed = snapshot("tts");
        fixed.withObject("endpoint").put("timeoutMs", 1000);
        assertThrows(ModelSpeechProvider.SpeechUnknownException.class, () -> execute(fixed));
        assertEquals(1, requests.get());
    }

    @Test
    void listenerCancellationDoesNotSubmitTheRequest() throws Exception {
        assertThrows(
                ModelSpeechProvider.SpeechUnknownException.class,
                () ->
                        ModelSpeechProvider.execute(
                                resources, snapshot("tts"), SECRET, null, okhttp3.Call::cancel));
        assertEquals(0, requests.get());
    }

    @Test
    void invalidOrTruncatedAsrResponseDoesNotBecomeAnEmptySuccess() throws Exception {
        for (String json : List.of("{\"text\":", "{}", "{\"text\":5}", "{\"text\":\"ok\"} {}")) {
            jsonResponse(json);
            assertThrows(
                    ModelSpeechProvider.SpeechUnknownException.class,
                    () -> execute(snapshot("asr")));
        }
        assertEquals(4, requests.get());
    }

    @Test
    void audioHeaderContentAndRequestedFormatMustAgree() throws Exception {
        mime = "audio/mpeg";
        assertEquals(
                "MODEL_SPEECH_AUDIO_INVALID",
                assertThrows(
                                ModelSpeechProvider.SpeechUnknownException.class,
                                () -> execute(snapshot("tts")))
                        .getMessage());
        mime = "audio/wav";
        var fixed = snapshot("tts");
        fixed.withObject("parameters").put("response_format", "mp3");
        assertEquals(
                "MODEL_SPEECH_FORMAT_MISMATCH",
                assertThrows(ModelSpeechProvider.SpeechUnknownException.class, () -> execute(fixed))
                        .getMessage());
        response = Arrays.copyOf(wav(), 50);
        assertThrows(
                ModelSpeechProvider.SpeechUnknownException.class, () -> execute(snapshot("tts")));
        assertEquals(3, requests.get());
    }

    @Test
    void malformedOrOversizedAudioIsRejectedBeforeNetwork() throws Exception {
        for (var input :
                List.of(
                        new ModelSpeechProvider.AudioInput(
                                "not audio".getBytes(StandardCharsets.UTF_8), "audio/wav", "a.wav"),
                        new ModelSpeechProvider.AudioInput(wav(), "image/png", "a.wav"),
                        new ModelSpeechProvider.AudioInput(
                                new byte[ModelSpeechProvider.MAX_AUDIO_BYTES + 1],
                                "audio/wav",
                                "big.wav"),
                        new ModelSpeechProvider.AudioInput(
                                wav(), "audio/wav", "evil\r\nheader.wav"))) {
            assertThrows(
                    ConfigurationStore.Failure.class,
                    () ->
                            ModelSpeechProvider.execute(
                                    resources, snapshot("asr"), SECRET, p -> input, c -> {}));
        }
        assertEquals(0, requests.get());
    }

    @Test
    void unsupportedAdapterCountAndReservedParametersNeverReachNetwork() throws Exception {
        var adapter = snapshot("tts");
        adapter.withObject("endpoint").put("adapter", "anthropic");
        assertThrows(ConfigurationStore.Failure.class, () -> execute(adapter));
        var none = snapshot("asr");
        none.putArray("assetPins");
        assertThrows(ConfigurationStore.Failure.class, () -> execute(none));
        var two = snapshot("asr");
        two.withArray("assetPins").add(two.at("/assetPins/0").deepCopy());
        assertThrows(ConfigurationStore.Failure.class, () -> execute(two));
        var reserved = snapshot("tts");
        reserved.withObject("parameters").put("model", "overridden");
        assertThrows(ConfigurationStore.Failure.class, () -> execute(reserved));
        assertEquals(0, requests.get());
    }

    @Test
    void attachmentAuthorizationErrorPropagatesBeforeProviderSubmission() throws Exception {
        var failure =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () ->
                                ModelSpeechProvider.execute(
                                        resources,
                                        snapshot("asr"),
                                        SECRET,
                                        p -> {
                                            throw fail(404, "ASSET_NOT_FOUND");
                                        },
                                        c -> {}));
        assertEquals("ASSET_NOT_FOUND", failure.getMessage());
        assertEquals(0, requests.get());
    }

    @Test
    void privateUnapprovedTargetCannotBeReached() throws Exception {
        var fixed = snapshot("tts");
        fixed.put("baseUrl", "https://example.invalid/v1");
        assertThrows(ConfigurationStore.Failure.class, () -> execute(fixed));
        assertEquals(0, requests.get());
    }

    @Test
    void oversizedResponseIsUnknownNotAReplayableFailure() throws Exception {
        response = new byte[ModelSpeechProvider.MAX_AUDIO_BYTES + 1];
        var failure =
                assertThrows(
                        ModelSpeechProvider.SpeechUnknownException.class,
                        () -> execute(snapshot("tts")));
        assertEquals("MODEL_SPEECH_RESPONSE_LIMIT", failure.getMessage());
        assertEquals(1, requests.get());
    }

    @Test
    void actualAacAndFlacContainersAreAcceptedAndOctetStreamIsDetected() throws Exception {
        // Generated locally from a 100 ms 440 Hz PCM tone using macOS afconvert; no vendor audio or
        // runtime codec dependency.
        Map<String, String> samples =
                Map.of(
                        "flac",
                        "ZkxhQwAAACISABIAAABSAATSC7gA8AAAEsCZq6s412YKuijlAV89wwdPhAAANgUAAABBcHBsZQEAAAAlAAAAV0FWRUZPUk1BVEVYVEVOU0lCTEVfQ0hBTk5FTF9NQVNLPTB4NP/4WggAgUwAAAA5AHIAqwDkARwBUrWZ2N8ZIkX6KSzL+CB5PJJzMyZnJJOZkzMhJlZJM+Z/PknM/JmZOzJkkzJJnJJJJ5JCSZzkkhhnpmZ8wzOXmHOfJPyeckzOeZJPJMyZTJlMkJMknTk5JP/kyT/yZOTlyZkkmZJDKSTJJMySZ5MzJOeT8z/JmTzmZ8zMy8wkJJlOSSQmeSSSTmSTMkkkPTJmZPMzknz+ZzMkmpkhMzJmckyUzJmGcknk8kJuSck+TMzmZPyZnMzcwhPmSTMkkmSTyZkkkzMmSEznzPmT/knvMmT6UySGZmSTKZkwkmUmTJJ5JJyTJ5mTJM+SeZzDOYZ3Pkhk5Pkkkkk55JJJJzk5MJOZ+Z6YfPzPmSczPJknJJMySSTmckyZmSTMzMJJlvMMn7Mk/5M+Z/SSGZMzJJmZPJJkkkzJmfIQzszOZk84ZnMpk+Sck7ISeTySczMmZySTmZMzISZWSTPmfz5JzP5mc7MmSTMkmckkknkkJJnOSSGGemZnzDM5eYc58k/J5yTM55kk8kzJlMmUyQkySdOTkk/+TJP/Jk5OXJmSSZkkMpJMkkzJJnkzMk55PzP8mZPOZnzMzLzCQkmU5JJCZ5JJJOZJMySSQ9MmZk8zOSfP5nMySamSEzMmZyTJTMmYZySeTyQm5JyT5MzOZk/JmczNzCE+ZJMySSZJPJmSSczOSEznzPmT/knvMmT6UySGZmSTKZkwkmUmTJJ5JJyTJ5mTJM+SeZzDOYZ3Pkhk5Pkkkkk55JJJJzk5MJOZ+Z6YfPzPmSczPJknJJMySSTmckyZmSTMzMJJlvMMn7Mk/5M+Z/SSGcyE5JmZPJJkkkzJmfIQzszOZk84ZnMpk+Sck7ISeTySczMmZySTmZMzISZWSTPmfz5JzP5mc7MmSTMkmckkknkkJJnOSSGGemZnzDM5eYc58k/J5yTM55kk8kzJlMmUyQkySdOTkk/+TJP/Jk5OXJmSSZkkMpJMkkzJJnkzMk55PzP8mZPOZnzMzLzCQkmU5JJCZ5JJJOZJMySSQ9MmZk8zOSfP5nMySamSEzMmZyTJTMmYZySeTyQm5JyT5MzOZk/JmczNzCE+ZJMySSZJPJmSSTMyZITOfM+ZP+Se8yZPpTJIZmZJMpmTCSZSZMknkknJMnmZMkz5J5nMM5hnc+SGTk+SSSSTnkkkknOTkwk5n5nph8/M+ZJzM8mSckkzJJJOZyTJmZJMzMwkmW8wyfsyT/kz5n9JIZzM5JmZPJJkkkzJmfIQzszOZk84ZnMpk+Sck7ISeTySczMmZySTmZMzISZWSTPmfz5JzPyZmTsyZJMySZySSSeSQkmc5JIYZ6ZmfMMzl5hznyT8nnJMznmSTyTMmUyZTJCTJJ05OST/5Mk/8mTk5cmZJJmSQykkySTMkmeTMyTnk/M/yZk85mfMzMvMJCSZTkkkJnkkkk5kkzJJJD0yZmTzM5J8/mczJJqZITMyZnJMlMyZhnJJ5PJCbknJPkzM5mT8mZzM3MIT5kkzJJJkk8mZJJzM5ITOfM+ZP+Se8yZPpTJIZmZJMpmTCSZSZMknkknJMnmZMkz5J5nMM5hnc+SGTk+SSSSTnkkkknOTkwk5n5nph8/M+ZJzM8mSckkzJJJOgE//+BoIAQAWA+YD5wPmAFqtJpMRiZMtWWsQxWqiMXLiaqly6XVVMRkycvJ1JyZOI1WteTJrVarJl0rLxNZaqxNZWsuWqstMplpl1k10mtMvgIYt",
                        "aac",
                        "//lMYAFgAADQAAf/+UxgF6AAAQQUrbRSOEH4/CUV22HLlaxcrL20Q8BDwESluqWmT7HmSHW+WE/oR97iHvP8b5HmP5pSX2O/SSR/hd/raJ/5ML/RpE/7rfyoIfqh+1JP7C/Yoh6I+ihHV/HUl5Y9fkfPnXiXoVBDnGVJ8U3pDScNJyuFEo25I47OksHGmXDk8G0hYnbl3Vo3OXNN72jY+ertavNrsFnoJqYyuWFmB3QtHT1Txdzz1H6nn493c9R09VVUWm9Zp+D/+UxgDUAAARQUrMA2GixMAhCCRnv6/x8OpbfF2yG5uRcp8P8nmlzN1uOeIRPRHU5KTOPlCmrRhjXfbZqw8lKmZdDa2vNLK1UXnXhgbwATiZAi1Kw9d3vZeflvdHH9LiQ7LAABtoTvCNOA//lMYArAAAEKFKzAVCsFBikBCQDGfb8v/fV3qGwFVABV65XVHGcW0lEoVC5ZZ5ZZZZepRinsoN73LLxuV18q1F3SyfSBWalqhQcwAAK0E4LAEJAKzBz/+UxgC6AAAQoUrMBGUgwEIQEKAKd+/2f9+tWtIK5iDATJVpZPLIyymotCsUwoLOz6HZ2dnZ2FnYWfWLCjs7CgsKObhvwwmATEyfCaT1EgWFgCYJpF7xVAIgAASDj/+UxgD0AAARAUrLR2QRRIAhCCUf3mTz04+96JOdMkVhFys42iAAB3EOZ/D/unZl1gPuTXJA64REtAgNWkIHVpFg/D75oGx+XHoP7Y9B78eg982b3X7au9rHuZRg1CGle4f/vKObgUfN/SfLfDv0tS1AxDsAABiK9UTv/5TGAI4AABKhSstHAiECrqu8PLq7/fQuVUjkHiHj5yuHDsdYbl2OrK4b9976+sl0i+sl1dfa9TSL7XqaRfSSySySySyT3u");
        for (var entry : samples.entrySet()) {
            response = Base64.getDecoder().decode(entry.getValue());
            mime = "application/octet-stream";
            var fixed = snapshot("tts");
            fixed.withObject("parameters").put("response_format", entry.getKey());
            var result = execute(fixed);
            assertEquals("audio/" + entry.getKey(), result.mime());
            assertArrayEquals(response, result.audio());
            assertThrows(
                    ConfigurationStore.Failure.class,
                    () ->
                            ModelSpeechProvider.audio(
                                    Arrays.copyOf(response, 8), "application/octet-stream"));
        }
        assertEquals(2, requests.get());
        assertEquals(
                "audio/wav", ModelSpeechProvider.audio(wav(), "application/octet-stream").mime());
    }

    @Test
    void explicitAsrProviderErrorIsKnownFailureAndLegacySecondsRemainZero() throws Exception {
        jsonResponse("{\"error\":{\"message\":\"controlled rejection\"}}");
        assertEquals(
                "MODEL_ASR_ERROR",
                assertThrows(ConfigurationStore.Failure.class, () -> execute(snapshot("asr")))
                        .getMessage());
        jsonResponse("{\"text\":\"\",\"usage\":{\"audio_seconds\":\"0\"}}");
        var result = execute(snapshot("asr"));
        assertEquals("0", result.usage().path("audio_seconds").asText());
        assertEquals("", result.text());
        assertEquals(2, requests.get());
    }
}
