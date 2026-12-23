package io.agentstudio.platform.models;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

class ModelCatalogImageExecutionTest {
    private static final String MODEL = "gpt-6.3-astra";
    private final ModelAssetsTest images = new ModelAssetsTest();

    @BeforeEach
    void setup() throws Exception {
        images.setup();
        var f = images.fixture;
        // Recreate a deployment saved before catalog imports advertised image input.
        f.db.tx(c -> {
            var model = (ObjectNode) f.resources.get(c, f.actor, "deployment", f.deployment, null, true);
            String providerId = model.path("providerId").asText();
            var provider = (ObjectNode) f.resources.get(c, f.actor, "provider", providerId, null, true);
            provider.put("catalogProviderId", "openai");
            f.resources.save(c, f.actor, "provider", providerId, provider, provider.path("revision").asLong());
            model.put("catalogModelId", MODEL)
                    .put("publicModelVersionId", Passwords.digest(MODEL))
                    .put("catalogRevision", "2026-09-27.1")
                    .putObject("parameterContracts");
            var config = (ObjectNode) model.path("config");
            config.put("model", MODEL).putObject("endpointConfig").putObject("chat")
                    .put("adapter", "openai-responses")
                    .put("parameterDialect", "standard")
                    .put("addressMode", "full-url")
                    .put("requestUrl", f.base + "/responses");
            ((ObjectNode) config.path("capabilities")).put("vision", false).putArray("parameters");
            return f.resources.save(c, f.actor, "deployment", f.deployment, model, model.path("revision").asLong());
        });
        f.provider.createContext("/v1/responses", exchange -> {
            try {
                f.bodies.add(ConfigurationStore.JSON.readTree(exchange.getRequestBody()));
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                String events = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"observed\"}\n\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{}}\n\n";
                exchange.getResponseBody().write(events.getBytes(StandardCharsets.UTF_8));
            } finally {
                exchange.close();
            }
        });
    }

    @AfterEach
    void stop() {
        images.stop();
    }

    private ObjectNode trial() {
        var input = (ObjectNode) images.fixture.input(false);
        ((ObjectNode) input.at("/variants/0")).remove("parameters");
        return input.put("parameterBase", "provider-default");
    }

    @Test
    void legacyCatalogVisionMatchesPickerAndHydratesOnlyOnTheWireAcrossTurns() throws Exception {
        var f = images.fixture;
        var picker = f.resources.listDeployments(WorkspaceScope.member(f.actor)).get(0);
        assertEquals(MODEL, picker.at("/config/model").asText());
        assertTrue(picker.at("/config/capabilities/vision").asBoolean());
        var file = images.upload();
        var input = trial();
        input.put("assetSessionId", images.session).putArray("attachments").add(file.path("id").asText());
        var first = f.models.submit(f.actor, input).get(0);
        var finished = f.done(first.path("id").asText());
        assertEquals("succeeded", finished.path("status").asText());
        assertEquals(file.path("sha256"), finished.at("/snapshot/assetPins/0/sha256"));

        var next = trial().put("conversationId", first.path("conversationId").asText()).put("input", "继续");
        var followup = f.done(f.models.submit(f.actor, next).get(0).path("id").asText());
        assertEquals("succeeded", followup.path("status").asText());
        assertEquals(2, f.bodies.size());
        assertEquals("继续", f.bodies.get(1).at("/input/2/content").asText());
        String encoded = Base64.getEncoder().encodeToString(ModelAssetsTest.png());
        String objectKey = images.objects.keySet().iterator().next();
        for (var body : f.bodies) {
            assertEquals(MODEL, body.path("model").asText());
            assertEquals("input_text", body.at("/input/0/content/0/type").asText());
            assertEquals("input_image", body.at("/input/0/content/1/type").asText());
            assertTrue(("data:image/png;base64," + encoded).equals(body.at("/input/0/content/1/image_url").asText()));
            assertFalse(body.toString().contains("assetPins"));
            assertFalse(body.toString().contains(objectKey));
        }
        for (var run : java.util.List.of(finished, followup)) {
            assertTrue(run.at("/snapshot/capabilities/vision").asBoolean());
            assertTrue(run.at("/attempts/0/request").toString().contains("image bytes omitted"));
            String view = run.toString();
            assertFalse(view.contains(encoded));
            assertFalse(view.contains(objectKey));
            assertFalse(view.contains("controlled-test-secret"));
        }
    }
}
