package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;

import java.nio.charset.StandardCharsets;
import java.util.*;

class ModelImageExecutionTest {
    ModelAssetsTest images;

    @BeforeEach
    void setup() throws Exception {
        images = new ModelAssetsTest();
        images.setup();
    }

    @AfterEach
    void stop() {
        images.stop();
    }

    @Test
    void threeAdaptersSendRealImageBlocksToControlledHttpAndKeepRequestEvidenceBounded()
            throws Exception {
        var f = images.fixture;
        var file = images.upload();
        String id = file.path("id").asText(),
                encoded = Base64.getEncoder().encodeToString(ModelAssetsTest.png());
        for (String adapter : List.of("openai", "anthropic", "openai-responses")) {
            String suffix = adapter.equals("anthropic") ? "messages" : "responses";
            if (!adapter.equals("openai"))
                f.provider.createContext(
                        "/v1/" + suffix,
                        x -> {
                            try {
                                f.bodies.add(ConfigurationStore.JSON.readTree(x.getRequestBody()));
                                f.requests.incrementAndGet();
                                x.getResponseHeaders().set("Content-Type", "text/event-stream");
                                x.sendResponseHeaders(200, 0);
                                String frames =
                                        adapter.equals("anthropic")
                                                ? "data:"
                                                      + " {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"observed\"}}\n\n"
                                                      + "data: {\"type\":\"message_stop\"}\n\n"
                                                : "data:"
                                                      + " {\"type\":\"response.output_text.delta\",\"delta\":\"observed\"}\n\n"
                                                      + "data:"
                                                      + " {\"type\":\"response.completed\",\"response\":{}}\n\n";
                                x.getResponseBody().write(frames.getBytes(StandardCharsets.UTF_8));
                                x.close();
                            } catch (Exception e) {
                                x.close();
                            }
                        });
            var deployment =
                    (ObjectNode)
                            f.resources
                                    .get(f.actor, "deployment", f.deployment)
                                    .path("config")
                                    .deepCopy();
            ((ObjectNode) deployment.path("capabilities")).put("vision", true);
            deployment
                    .putObject("endpointConfig")
                    .putObject("chat")
                    .put("adapter", adapter)
                    .put("addressMode", "inherit");
            f.resources.deployment(f.actor, f.deployment, deployment);
            var input = (ObjectNode) f.input(false);
            input.put("assetSessionId", images.session).putArray("attachments").add(id);
            String run = f.models.submit(f.actor, input).get(0).path("id").asText();
            var finished = f.done(run);
            assertEquals("succeeded", finished.path("status").asText(), finished.toString());
            var body = f.bodies.get(f.bodies.size() - 1);
            if (adapter.equals("anthropic")) {
                assertEquals(encoded, body.at("/messages/0/content/1/source/data").asText());
                assertEquals(
                        "image/png", body.at("/messages/0/content/1/source/media_type").asText());
            } else if (adapter.equals("openai-responses")) {
                assertEquals("input_image", body.at("/input/0/content/1/type").asText());
                assertEquals(
                        "data:image/png;base64," + encoded,
                        body.at("/input/0/content/1/image_url").asText());
            } else
                assertEquals(
                        "data:image/png;base64," + encoded,
                        body.at("/messages/0/content/1/image_url/url").asText());
            assertFalse(body.toString().contains("assetPins"));
            assertFalse(finished.toString().contains(encoded));
            assertTrue(
                    finished.at("/attempts/0/request").toString().contains("image bytes omitted"));
            assertEquals(file.path("sha256"), finished.at("/snapshot/assetPins/0/sha256"));
        }
        assertEquals(3, f.requests.get());
    }

    @Test
    void imageHistorySurvivesSoftDeletionAndTextOnlyModelsRejectNewImages() throws Exception {
        var f = images.fixture;
        var file = images.upload();
        var input = (ObjectNode) f.input(false);
        input.put("assetSessionId", images.session)
                .putArray("attachments")
                .add(file.path("id").asText());
        assertEquals(
                "MODEL_VISION_UNSUPPORTED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.models.submit(f.actor, input))
                        .getMessage());
        assertEquals(0, f.requests.get());
        var deployment =
                (ObjectNode)
                        f.resources
                                .get(f.actor, "deployment", f.deployment)
                                .path("config")
                                .deepCopy();
        ((ObjectNode) deployment.path("capabilities")).put("vision", true);
        f.resources.deployment(f.actor, f.deployment, deployment);
        var first = f.models.submit(f.actor, input).get(0);
        assertEquals("succeeded", f.done(first.path("id").asText()).path("status").asText());
        images.assets.delete(f.actor, file.path("id").asText());
        var next = (ObjectNode) f.input(false);
        next.put("conversationId", first.path("conversationId").asText());
        assertEquals(
                "succeeded",
                f.done(f.models.submit(f.actor, next).get(0).path("id").asText())
                        .path("status")
                        .asText());
        assertTrue(
                f.bodies
                        .get(1)
                        .at("/messages/0/content/1/image_url/url")
                        .asText()
                        .startsWith("data:image/png;base64,"));
        assertTrue(f.bodies.get(1).at("/messages/2/content").isTextual());
    }
}
