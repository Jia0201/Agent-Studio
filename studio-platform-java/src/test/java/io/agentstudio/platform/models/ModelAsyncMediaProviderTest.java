package io.agentstudio.platform.models;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.*;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class ModelAsyncMediaProviderTest {
    HttpServer server;
    Resources resources;
    String base;
    String reply = "{}", method, path, authorization, async, request;
    int responseStatus = 200;
    boolean disconnect;
    AtomicInteger calls = new AtomicInteger();
    static final String SECRET = "controlled-protocol-secret";

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                e -> {
                    calls.incrementAndGet();
                    method = e.getRequestMethod();
                    path = e.getRequestURI().toString();
                    authorization = e.getRequestHeaders().getFirst("Authorization");
                    async = e.getRequestHeaders().getFirst("X-DashScope-Async");
                    request = new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    if (disconnect) {
                        e.close();
                        return;
                    }
                    byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                    e.getResponseHeaders().set("Content-Type", "application/json");
                    e.getResponseHeaders().set("X-Request-Id", "fixture-request-1");
                    e.sendResponseHeaders(responseStatus, bytes.length == 0 ? -1 : bytes.length);
                    if (bytes.length > 0) e.getResponseBody().write(bytes);
                    e.close();
                });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        resources = new Resources(null, new byte[32], Set.of(base));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    ObjectNode snapshot(String adapter, String operation) {
        var s =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("model", "controlled-model")
                        .put("operation", operation)
                        .put("baseUrl", base)
                        .put("input", "a test prompt");
        s.putObject("endpoint")
                .put("adapter", adapter)
                .put("requestUrl", base + "/submit")
                .put("addressMode", "inherit")
                .put("timeoutMs", 1000);
        s.putObject("parameters").put("seed", 0);
        s.putArray("assetPins");
        return s;
    }

    ModelAsyncMediaProvider.Submitted submit(ObjectNode s) throws Exception {
        return ModelAsyncMediaProvider.submit(resources, s, SECRET, null, c -> {});
    }

    ModelAsyncMediaProvider.Status poll(ObjectNode s) throws Exception {
        return ModelAsyncMediaProvider.poll(resources, s, SECRET, "job_1", c -> {});
    }

    ModelAsyncMediaProvider.CancelReceipt cancel(ObjectNode s) throws Exception {
        return ModelAsyncMediaProvider.cancel(resources, s, SECRET, "job_1", c -> {});
    }

    byte[] png() throws Exception {
        var out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(
                new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "png",
                out);
        return out.toByteArray();
    }

    String multipartField(String name) {
        var match =
                java.util.regex.Pattern.compile(
                                "(?s)name=\""
                                        + java.util.regex.Pattern.quote(name)
                                        + "\"[^\\r"
                                        + "\\n"
                                        + "]*\\r"
                                        + "\\n"
                                        + "(?:[^\\r"
                                        + "\\n"
                                        + "]+\\r"
                                        + "\\n"
                                        + ")*\\r"
                                        + "\\n"
                                        + "(.*?)\\r"
                                        + "\\n"
                                        + "--")
                        .matcher(request);
        assertTrue(match.find(), "Missing multipart field " + name);
        return match.group(1);
    }

    @Test
    void openAiVideoSubmitUsesRealMultipartAndPreservesZeroParameter() throws Exception {
        reply = "{\"id\":\"job_1\",\"status\":\"queued\"}";
        var result = submit(snapshot("openai", "video"));
        assertEquals("job_1", result.jobId());
        assertEquals("fixture-request-1", result.requestId());
        assertNull(result.usage());
        assertEquals("POST", method);
        assertEquals("/submit", path);
        assertEquals("Bearer " + SECRET, authorization);
        assertNull(async);
        assertEquals("controlled-model", multipartField("model"));
        assertEquals("0", multipartField("seed"));
        assertFalse(result.evidence().toString().contains(SECRET));
    }

    @Test
    void dashscopeImageAndEditSendPinnedReferenceAndNativeMessages() throws Exception {
        for (String operation : List.of("image", "image-edit")) {
            var s = snapshot("dashscope-image", operation);
            s.withArray("assetPins").addObject().put("id", "fixed-image").put("revision", 3);
            byte[] bytes = png();
            reply = "{\"output\":{\"task_id\":\"job_1\"}}";
            var result =
                    ModelAsyncMediaProvider.submit(
                            resources,
                            s,
                            SECRET,
                            pin -> {
                                assertEquals(3, pin.path("revision").asInt());
                                return new ModelAssets.Opened(
                                        ConfigurationStore.JSON
                                                .createObjectNode()
                                                .put("mime", "image/png")
                                                .put("name", "reference.png"),
                                        bytes);
                            },
                            c -> {});
            assertEquals("job_1", result.jobId());
            assertEquals("enable", async);
            var body = ConfigurationStore.JSON.readTree(request);
            assertEquals(0, body.at("/parameters/seed").asInt());
            assertEquals("user", body.at("/input/messages/0/role").asText());
            assertEquals(
                    "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes),
                    body.at("/input/messages/0/content/0/image").asText());
            assertEquals("a test prompt", body.at("/input/messages/0/content/1/text").asText());
        }
    }

    @Test
    void dashscopeVideoUsesSingleImageAndRejectsSilentReferenceLoss() throws Exception {
        var s = snapshot("dashscope-video", "video");
        s.withArray("assetPins").addObject().put("id", "image-1");
        reply = "{\"output\":{\"task_id\":\"job_1\"}}";
        ModelAsyncMediaProvider.submit(
                resources,
                s,
                SECRET,
                p ->
                        new ModelAssets.Opened(
                                ConfigurationStore.JSON.createObjectNode().put("mime", "image/png"),
                                png()),
                c -> {});
        var body = ConfigurationStore.JSON.readTree(request);
        assertEquals("a test prompt", body.at("/input/prompt").asText());
        assertTrue(body.at("/input/img_url").asText().startsWith("data:image/png;base64,"));
        s.withArray("assetPins").addObject().put("id", "image-2");
        assertEquals(
                "VIDEO_REFERENCE_LIMIT",
                assertThrows(ConfigurationStore.Failure.class, () -> submit(s)).getMessage());
        assertEquals(1, calls.get());
    }

    @Test
    void productionFileInputsUseActualMultipartAndStreamingBase64ThenClose() throws Exception {
        for (String adapter : List.of("openai", "dashscope-image", "dashscope-video")) {
            var s = snapshot(adapter, adapter.equals("dashscope-image") ? "image-edit" : "video");
            s.withArray("assetPins").addObject().put("id", "fixed-image").put("revision", 7);
            java.nio.file.Path file = ModelMediaFiles.temporary();
            byte[] bytes = png();
            java.nio.file.Files.write(file, bytes);
            reply =
                    adapter.equals("openai")
                            ? "{\"id\":\"job_1\"}"
                            : "{\"output\":{\"task_id\":\"job_1\"}}";
            var result =
                    ModelAsyncMediaProvider.submitFile(
                            resources,
                            s,
                            SECRET,
                            pin -> {
                                assertEquals(7, pin.path("revision").asInt());
                                return new ModelAssets.OpenedFile(
                                        ConfigurationStore.JSON
                                                .createObjectNode()
                                                .put("mime", "image/png")
                                                .put("name", "reference.png"),
                                        file);
                            },
                            c -> {});
            assertEquals("job_1", result.jobId());
            assertFalse(java.nio.file.Files.exists(file));
            if (adapter.equals("openai")) {
                assertEquals("0", multipartField("seed"));
                assertTrue(
                        request.contains("name=\"input_reference\"; filename=\"reference.png\""));
            } else {
                var body = ConfigurationStore.JSON.readTree(request);
                String data =
                        body.at(
                                        adapter.equals("dashscope-image")
                                                ? "/input/messages/0/content/0/image"
                                                : "/input/img_url")
                                .asText();
                assertEquals(
                        "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes), data);
                assertEquals(0, body.at("/parameters/seed").asInt());
            }
        }
    }

    @Test
    void dashscopeImagePollCollectsAndDeduplicatesActualResultVariants() throws Exception {
        reply =
                "{\"output\":{\"task_id\":\"job_1\",\"task_status\":\"SUCCEEDED\",\"choices\":[{\"message\":{\"content\":[{\"image\":\""
                        + base
                        + "/one.png\"}]}}],\"results\":[{\"image\":\""
                        + base
                        + "/one.png\"},{\"url\":\""
                        + base
                        + "/two.png\"}]},\"usage\":{\"image_count\":2,\"total_tokens\":0,\"secret\":\"hidden\"}}";
        var result = poll(snapshot("dashscope-image", "image"));
        assertEquals("/api/v1/tasks/job_1", path);
        assertEquals("GET", method);
        assertEquals(ModelAsyncMediaProvider.State.SUCCEEDED, result.state());
        assertEquals(2, result.assets().size());
        assertEquals(0, result.usage().path("total_tokens").asInt());
        assertEquals(2, result.usage().path("image_count").asInt());
        assertFalse(result.usage().has("secret"));
        assertFalse(result.evidence().toString().contains("one.png"));
        assertEquals(1, calls.get());
    }

    @Test
    void videoCompletionReturnsDurationWithoutDownloadingOrInventingUsage() throws Exception {
        reply = "{\"id\":\"job_1\",\"status\":\"completed\",\"seconds\":\"8\"}";
        var open = poll(snapshot("openai", "video"));
        assertEquals("/videos/job_1", path);
        assertEquals(
                List.of(new ModelAsyncMediaProvider.Source("provider-content", "job_1")),
                open.assets());
        assertEquals(8d, open.videoSeconds());
        assertNull(open.usage());
        reply =
                "{\"output\":{\"task_id\":\"job_1\",\"task_status\":\"SUCCEEDED\",\"video_url\":\""
                        + base
                        + "/output.mp4\"},\"usage\":{\"duration\":6}}";
        var dash = poll(snapshot("dashscope-video", "video"));
        assertEquals(6d, dash.videoSeconds());
        assertEquals("url", dash.assets().get(0).kind());
        assertEquals(2, calls.get());
    }

    @Test
    void statusMissingUnknownFailureAndIdentityMismatchAreNotSuccess() throws Exception {
        var s = snapshot("openai", "video");
        reply = "{}";
        assertThrows(IOException.class, () -> poll(s));
        for (String status : List.of("", "new-provider-state")) {
            reply = "{\"id\":\"job_1\",\"status\":\"" + status + "\"}";
            assertEquals(ModelAsyncMediaProvider.State.UNKNOWN, poll(s).state());
        }
        reply = "{\"id\":\"job_1\",\"status\":\"running\"}";
        assertEquals(ModelAsyncMediaProvider.State.PENDING, poll(s).state());
        reply =
                "{\"id\":\"job_1\",\"status\":\"failed\",\"error\":{\"code\":\"FILTERED\",\"message\":\"private"
                    + " detail\"}}";
        var result = poll(s);
        assertEquals(ModelAsyncMediaProvider.State.FAILED, result.state());
        assertEquals("FILTERED", result.errorCode());
        assertFalse(result.evidence().toString().contains("private detail"));
        reply = "{\"id\":\"other_job\",\"status\":\"completed\"}";
        assertEquals(
                "MODEL_MEDIA_JOB_MISMATCH",
                assertThrows(IOException.class, () -> poll(s)).getMessage());
    }

    @Test
    void cancellationAcknowledgementNeverPretendsTerminalState() throws Exception {
        var open = snapshot("openai", "video");
        ((ObjectNode) open.get("endpoint")).put("cancelUrlTemplate", base + "/cancel/{taskId}");
        reply = "";
        var receipt = cancel(open);
        assertTrue(receipt.accepted());
        assertEquals(ModelAsyncMediaProvider.State.UNKNOWN, receipt.confirmedState());
        assertEquals("DELETE", method);
        reply = "{\"status\":\"cancelled\"}";
        assertEquals(ModelAsyncMediaProvider.State.UNKNOWN, cancel(open).confirmedState());
        reply = "{\"id\":\"job_1\",\"status\":\"cancelled\"}";
        assertEquals(ModelAsyncMediaProvider.State.CANCELLED, cancel(open).confirmedState());
        reply = "{\"id\":\"job_1\",\"status\":\"completed\",\"id\":\"job_1\"}";
        assertEquals(ModelAsyncMediaProvider.State.SUCCEEDED, cancel(open).confirmedState());
        var dash = snapshot("dashscope-video", "video");
        ((ObjectNode) dash.get("endpoint"))
                .put("cancelUrlTemplate", base + "/tasks/{taskId}/cancel");
        reply = "{\"output\":{\"task_id\":\"job_1\",\"task_status\":\"RUNNING\"}}";
        assertEquals(ModelAsyncMediaProvider.State.PENDING, cancel(dash).confirmedState());
        assertEquals("POST", method);
        reply = "{\"output\":{\"task_id\":\"job_1\",\"task_status\":\"CANCELED\"}}";
        assertEquals(ModelAsyncMediaProvider.State.CANCELLED, cancel(dash).confirmedState());
        reply = "{\"error\":{\"code\":\"rejected\"}}";
        assertEquals(
                "MODEL_CANCEL_REJECTED",
                assertThrows(ConfigurationStore.Failure.class, () -> cancel(dash)).getMessage());
        disconnect = true;
        int before = calls.get();
        assertThrows(IOException.class, () -> cancel(dash));
        assertEquals(before + 1, calls.get());
    }

    @Test
    void fullUrlRequiresExplicitStatusAndCancellationRequiresExplicitTemplate() throws Exception {
        var s = snapshot("openai", "video");
        var endpoint = (ObjectNode) s.get("endpoint");
        endpoint.put("addressMode", "full-url");
        assertEquals(
                "MODEL_STATUS_ENDPOINT_REQUIRED",
                assertThrows(ConfigurationStore.Failure.class, () -> poll(s)).getMessage());
        assertEquals(
                "MODEL_CANCEL_UNSUPPORTED",
                assertThrows(ConfigurationStore.Failure.class, () -> cancel(s)).getMessage());
        assertEquals(0, calls.get());
        endpoint.put("statusUrlTemplate", base + "/custom/status/{taskId}");
        reply = "{\"id\":\"job_1\",\"status\":\"queued\"}";
        assertEquals(ModelAsyncMediaProvider.State.PENDING, poll(s).state());
        assertEquals("/custom/status/job_1", path);
        assertEquals(
                "INVALID_PROVIDER_JOB_ID",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        ModelAsyncMediaProvider.poll(
                                                resources, s, SECRET, "../job", c -> {}))
                        .getMessage());
        assertEquals(1, calls.get());
    }

    @Test
    void missingTaskIdTruncatedResponseAndDisconnectedPostAreNeverReplayed() throws Exception {
        var s = snapshot("openai", "video");
        reply = "{}";
        assertThrows(IOException.class, () -> submit(s));
        assertEquals(1, calls.get());
        reply = "{\"id\":";
        assertThrows(IOException.class, () -> submit(s));
        assertEquals(2, calls.get());
        disconnect = true;
        assertThrows(IOException.class, () -> submit(s));
        assertEquals(3, calls.get());
    }

    @Test
    void httpErrorsAndUnsafeOutputDoNotExposeCredentialsOrFollowRedirects() throws Exception {
        var s = snapshot("dashscope-video", "video");
        responseStatus = 429;
        reply = "{\"error\":\"" + SECRET + "\"}";
        assertEquals(
                "MODEL_HTTP_429",
                assertThrows(ConfigurationStore.Failure.class, () -> submit(s)).getMessage());
        responseStatus = 302;
        assertEquals(
                "MODEL_HTTP_302",
                assertThrows(ConfigurationStore.Failure.class, () -> poll(s)).getMessage());
        responseStatus = 200;
        reply =
                "{\"output\":{\"task_id\":\"job_1\",\"task_status\":\"SUCCEEDED\",\"video_url\":\"https://media.invalid/?key="
                        + SECRET
                        + "\"}}";
        assertEquals(
                "MEDIA_SOURCE_CREDENTIAL_LEAK",
                assertThrows(ConfigurationStore.Failure.class, () -> poll(s)).getMessage());
        assertEquals(3, calls.get());
    }
}
