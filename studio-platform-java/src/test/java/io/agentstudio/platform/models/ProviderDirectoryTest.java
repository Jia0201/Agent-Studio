package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.json;
import static io.agentstudio.platform.persistence.Jdbc.node;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.resources.Resources;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class ProviderDirectoryTest {
    private static Set<String> parameterKeys(JsonNode deployment) {
        var keys = new HashSet<String>();
        deployment.at("/config/capabilities/parameters").forEach(key -> keys.add(key.asText()));
        return keys;
    }

    private static JsonNode provider(Resources resources, String id) {
        for (var p : resources.catalog.path("providers"))
            if (id.equals(p.path("id").asText())) return p;
        throw new AssertionError();
    }

    @Test
    void resolvesOnlyOfficialDirectoryPaths() throws Exception {
        var r = new Resources(null, new byte[32], Set.of());
        var expected = Map.of(
                "deepseek", "https://api.deepseek.com/models",
                "openai", "https://api.openai.com/v1/models",
                "anthropic", "https://api.anthropic.com/v1/models",
                "google", "https://generativelanguage.googleapis.com/v1beta/models",
                "kimi", "https://api.moonshot.cn/v1/models",
                "glm", "https://open.bigmodel.cn/api/paas/v4/models",
                "minimax", "https://api.minimax.cn/v1/models",
                "doubao", "https://ark.cn-beijing.volces.com/api/v3/models",
                "xiaomi", "https://api.xiaomimimo.com/v1/models");
        expected.forEach((id, url) -> assertEquals(url,
                new ProviderDirectory(r, provider(r, id)).directoryUrl("default", "")));
        var qwen = new ProviderDirectory(r, provider(r, "qwen"));
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1/models",
                qwen.directoryUrl("public-cn", ""));
        assertEquals("https://team.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/models",
                qwen.directoryUrl("business-cn", "team"));
        assertThrows(Failure.class, () -> qwen.directoryUrl("business-cn", "a.example.org/"));
        assertThrows(Failure.class, () -> qwen.directoryUrl("default", ""));
    }

    @Test
    void newIdsAreDiscoveredImportedAndRecheckedWithoutCaching() throws Exception {
        var f = new AgentApplicationsApiTest();
        f.setup();
        var actor = f.actor;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        var r = new Resources(f.db, new byte[32], Set.of(base + "/models", base + "/responses"));
        var catalog = new ProviderCatalog(r);
        ((ObjectNode) provider(r, "openai").at("/routes/0")).put("requestUrl", base + "/responses");
        var secret = UUID.randomUUID().toString();
        var input = JSON.createObjectNode().put("apiKey", secret).put("profileId", "default");
        var ids = new AtomicReference<>(List.of("gpt-next", "text-embedding-upcoming"));
        var calls = new AtomicInteger();
        server.createContext("/v1/models", x -> {
            try (x) {
                calls.incrementAndGet();
                if (!("Bearer " + secret).equals(x.getRequestHeaders().getFirst("Authorization"))) {
                    x.sendResponseHeaders(401, -1);
                    return;
                }
                var rows = ids.get().stream().map(mid -> Map.of("id", mid)).toList();
                byte[] data = JSON.writeValueAsBytes(Map.of("data", rows));
                x.sendResponseHeaders(200, data.length);
                x.getResponseBody().write(data);
            }
        });
        server.start();
        try {
            var first = node(catalog.discover("openai", input));
            assertEquals(2, first.path("models").size());
            assertEquals("gpt-next", first.at("/models/0/id").asText());
            assertEquals("chat", first.at("/models/0/operations/0").asText());
            assertTrue(first.at("/models/1/operations").isEmpty());
            assertTrue(r.list(actor, "credential").isEmpty());
            var add = input.deepCopy().put("source", "live").put("idempotencyKey", "sample-01");
            add.putArray("modelIds").add("gpt-next");
            var imported = node(catalog.importConnection(actor, "openai", add));
            assertEquals(imported, node(catalog.importConnection(actor, "openai", add)));
            assertEquals(2, calls.get());
            String deploymentId = imported.at("/deploymentIds/0").asText();
            var deployment = r.get(actor, "deployment", deploymentId);
            assertEquals("gpt-next", deployment.at("/config/model").asText());
            assertEquals("openai-responses", deployment.at("/config/endpointConfig/chat/adapter").asText());
            assertFalse(deployment.toString().contains(secret));
            assertTrue(parameterKeys(deployment).containsAll(List.of("system", "max_tokens")));
            var settings = node(r.parameterSettings(actor, deploymentId, "chat"));
            assertEquals(deployment.at("/parameterContracts/chat/definitions"),
                    settings.path("definitions"));
            long version = settings.path("parameterDefinitionVersion").asLong();
            assertTrue(version > 0);
            r.parameterDefaults(actor, deploymentId, node(Map.of("operation", "chat",
                    "expectedDefinitionVersion", version, "settings",
                    Map.of("max_tokens", Map.of("mode", "custom", "value", 512)))));
            assertEquals(512, node(r.parameterSettings(actor, deploymentId, "chat"))
                    .at("/resolvedParameters/max_tokens").asInt());
            ids.set(List.of("gpt-newer"));
            var refreshed = node(catalog.discover("openai", input));
            assertEquals("gpt-newer", refreshed.at("/models/0/id").asText());
            assertFalse(refreshed.toString().contains(secret));
            assertEquals(3, calls.get());
            add.put("idempotencyKey", "sample-02");
            assertEquals("INVALID_CATALOG_MODEL", assertThrows(Failure.class,
                    () -> catalog.importConnection(actor, "openai", add)).getMessage());
            assertEquals(1, r.list(actor, "deployment").size());
            assertEquals(1, r.list(actor, "credential").size());
            ids.set(List.of());
            assertTrue(node(catalog.discover("openai", input)).path("models").isEmpty());
            assertEquals(5, calls.get());

            ids.set(List.of("gpt-image-next"));
            add.put("idempotencyKey", "sample-03").putArray("modelIds").add("gpt-image-next");
            var image = node(catalog.importConnection(actor, "openai", add));
            var media = r.get(actor, "deployment", image.at("/deploymentIds/0").asText());
            assertFalse(media.path("parameterContracts").has("chat"));
            assertTrue(media.at("/config/capabilities/parameters").isEmpty());
            assertThrows(Failure.class, () -> ModelParameters.definitions(media, "chat"));
            assertFalse(media.at("/config/capabilities/vision").asBoolean());

            ids.set(List.of("gpt-6.3-astra"));
            add.put("idempotencyKey", "sample-04").putArray("modelIds").add("gpt-6.3-astra");
            var multimodal = node(catalog.importConnection(actor, "openai", add));
            String visionId = multimodal.at("/deploymentIds/0").asText();
            var vision = r.get(actor, "deployment", visionId);
            assertTrue(vision.at("/config/capabilities/vision").asBoolean());
            var edit = input.objectNode();
            edit.set("capabilities", vision.at("/config/capabilities").deepCopy());
            edit.withObject("capabilities").put("vision", false);
            assertFalse(r.updateModel(actor, visionId, edit).at("/config/capabilities/vision").asBoolean());
            assertFalse(CatalogVision.capabilities(r.get(actor, "deployment", visionId),
                    r.get(actor, "provider", vision.path("providerId").asText())).path("vision").asBoolean());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void legacyChatFallbackIsReadOnlyAndRespectsPublishedAndCustomParameters() throws Exception {
        var legacy = JSON.readTree("""
                {"id":"gpt-next","displayName":"gpt-next","routeIds":["responses"],"parameterContracts":{}}
                """);
        var model = (ObjectNode) JSON.readTree("""
                {"catalogModelId":"gpt-next","catalogRevision":"2026-09-27.1","parameterContracts":{},
                 "config":{"model":"gpt-next","parameters":{},
                   "capabilities":{"operations":["chat"],"parameters":[],"vision":false,"cancel":false},
                   "endpointConfig":{"chat":{"adapter":"openai-responses","parameterDialect":"standard",
                     "addressMode":"full-url","requestUrl":"https://api.openai.com/v1/responses",
                     "timeoutMs":120000}}}}
                """);
        model.put("publicModelVersionId", Passwords.digest(json(legacy)));
        var before = model.deepCopy();
        var definitions = ModelParameters.definitions(model, "chat");
        assertTrue(definitions.findValuesAsText("key").containsAll(List.of("system", "max_tokens")));
        var view = Resources.enrichDeployment(model, node(Map.of("catalogProviderId", "openai")), null);
        assertTrue(parameterKeys(view).contains("max_tokens"));
        assertEquals(before, model);

        var custom = model.deepCopy();
        custom.remove(List.of("catalogModelId", "catalogRevision", "publicModelVersionId"));
        assertTrue(ModelParameters.definitions(custom, "chat").isEmpty());
        assertTrue(Resources.enrichDeployment(custom, null, null)
                .at("/config/capabilities/parameters").isEmpty());
        var published = model.deepCopy();
        published.withObject("parameterContracts").putObject("chat").putArray("definitions");
        assertTrue(ModelParameters.definitions(published, "chat").isEmpty());
        assertTrue(Resources.enrichDeployment(published, null, null)
                .at("/config/capabilities/parameters").isEmpty());
        model.withObject("/config/capabilities").putArray("parameters").add("system");
        assertEquals(List.of("system"), ModelParameters.definitions(model, "chat").findValuesAsText("key"));
    }
}
