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
    void nativeVectorRequestsAndResultsUseDashScopeEnvelopes() throws Exception {
        var r = new Resources(null, new byte[32], Set.of());
        var snapshot = JSON.createObjectNode();
        snapshot.putArray("documents").add("document");
        var parameters = snapshot.putObject("parameters");
        var endpoint = snapshot.putObject("endpoint");
        for (var route : provider(r, "qwen").path("routes")) {
            endpoint.set("requestUrl", route.path("requestUrl"));
            switch (route.path("id").asText()) {
                case "multimodal-embedding" -> {
                    snapshot.put("operation", "embedding").put("model", "qwen3-vl-embedding");
                    parameters.put("dimensions", 2);
                    var body = ModelStructuredProvider.request(snapshot);
                    assertEquals("document", body.at("/input/contents/0/text").asText());
                    assertEquals(2, body.at("/parameters/dimension").asInt());
                    var response = JSON.readTree("""
                            {"output":{"embeddings":[{"index":0,"embedding":[0.1,0.2]}]}}
                            """);
                    assertEquals(2, ModelStructuredProvider.result(snapshot, response).path("dimensions").asInt());
                }
                case "rerank" -> {
                    snapshot.put("operation", "rerank").put("model", "gte-rerank-v2").put("input", "query");
                    parameters.removeAll().put("top_n", 1);
                    var body = ModelStructuredProvider.request(snapshot);
                    assertEquals("query", body.at("/input/query").asText());
                    assertEquals("document", body.at("/input/documents/0").asText());
                    var response = JSON.readTree("""
                            {"output":{"results":[{"index":0,"relevance_score":0.7}]}}
                            """);
                    assertEquals(0.7, ModelStructuredProvider.result(snapshot, response).at("/0/score").asDouble());
                }
            }
        }
    }

    @Test
    void qwenImportsNativeRoutesAndChecksManualChoicesAgainstCurrentDirectory() throws Exception {
        var f = new AgentApplicationsApiTest();
        f.setup();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        var resources = new Resources(f.db, new byte[32], Set.of(base + "/models"));
        var catalog = new ProviderCatalog(resources);
        ((ObjectNode) provider(resources, "qwen").at("/routes/0")).put("requestUrl", base + "/chat/completions");
        server.createContext("/v1/models", x -> {
            try (x) {
                var data = JSON.writeValueAsBytes(Map.of("data", List.of(
                        Map.of("id", "text-embedding-v4"), Map.of("id", "qwen3-vl-embedding"),
                        Map.of("id", "gte-rerank-v2"), Map.of("id", "vendor-unknown"))));
                x.sendResponseHeaders(200, data.length);
                x.getResponseBody().write(data);
            }
        });
        server.start();
        try {
            var input = JSON.createObjectNode().put("apiKey", UUID.randomUUID().toString())
                    .put("profileId", "public-cn");
            var models = node(catalog.discover("qwen", input)).path("models");
            assertEquals(4, models.size());
            var add = input.deepCopy().put("source", "live").put("idempotencyKey", "test-qwen");
            var ids = add.putArray("modelIds");
            models.forEach(model -> ids.add(model.path("id")));
            var choices = add.putObject("routeChoices");
            for (var pair : Map.of("vendor-unknown", "image-sync", "text-embedding-v4", "chat",
                    "absent", "rerank").entrySet()) {
                choices.removeAll().put(pair.getKey(), pair.getValue());
                assertEquals("INVALID_CATALOG_MODEL", assertThrows(Failure.class,
                        () -> catalog.importConnection(f.actor, "qwen", add)).getMessage());
            }
            assertTrue(resources.list(f.actor, "credential").isEmpty());
            choices.removeAll().put("vendor-unknown", "embedding");
            var result = node(catalog.importConnection(f.actor, "qwen", add));
            var expected = Map.of("text-embedding-v4", "/compatible-mode/v1/embeddings",
                    "qwen3-vl-embedding", "/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding",
                    "gte-rerank-v2", "/api/v1/services/rerank/text-rerank/text-rerank",
                    "vendor-unknown", "/compatible-mode/v1/embeddings");
            assertEquals(4, result.path("deploymentIds").size());
            for (var deployment : result.path("deploymentIds")) {
                var config = resources.get(f.actor, "deployment", deployment.asText()).path("config");
                var id = config.path("model").asText();
                String operation = id.contains("rerank") ? "rerank" : "embedding";
                assertEquals(node(List.of(operation)), config.at("/capabilities/operations"));
                assertEquals("https://dashscope.aliyuncs.com" + expected.get(id),
                        config.path("endpointConfig").path(operation).path("requestUrl").asText());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void windowDiscoveryIsBoundToExactModelAndChatRouteAndDoesNotMutateTheCatalog() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        var r = new Resources(null, new byte[32], Set.of(base + "/models"));
        var catalog = JSON.createObjectNode().put("id", "openai").put("defaultRouteId", "responses");
        var routes = catalog.putArray("routes");
        for (String id : List.of("responses", "other")) {
            routes.addObject().put("id", id).put("runtimeStatus", "implemented-unverified")
                    .put("adapter", "openai-responses")
                    .put("requestUrl", base + (id.equals("responses") ? "/responses" : "/other/responses"))
                    .putArray("operations").add("chat");
        }
        var models = catalog.putArray("models");
        models.addObject().put("id", "chat").putArray("routeIds").add("responses");
        models.addObject().put("id", "chat-v2").put("contextWindow", 32000).putArray("routeIds").add("responses");
        models.addObject().put("id", "other").putArray("routeIds").add("other");
        server.createContext("/v1/models", x -> {
            try (x) {
                var bytes = JSON.writeValueAsBytes(Map.of("data", List.of(
                        Map.of("id", "chat", "context_length", 8192),
                        Map.of("id", "chat-v2", "context_length", 131072),
                        Map.of("id", "other", "context_length", 65536))));
                x.sendResponseHeaders(200, bytes.length);
                x.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var input = JSON.createObjectNode().put("apiKey", UUID.randomUUID().toString()).put("profileId", "default");
            var plan = new ProviderDirectory(r, catalog).read(input).plan();
            var capacities = new HashMap<String, Integer>();
            for (var item : plan.selected())
                capacities.put(item.model().path("id").asText(), item.model().path("contextWindow").asInt());
            assertEquals(Map.of("chat", 8192, "chat-v2", 32000, "other", 0), capacities);
            assertFalse(models.get(0).has("contextWindow"));
        } finally {
            server.stop(0);
        }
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
                var rows = ids.get().stream().map(mid -> Map.of(
                        "id", mid, "context_length", mid.equals("gpt-next") ? 131072 : 8192)).toList();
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
            assertEquals("embedding", first.at("/models/1/operations/0").asText());
            assertTrue(r.list(actor, "credential").isEmpty());
            var add = input.deepCopy().put("source", "live").put("idempotencyKey", "sample-01");
            add.putArray("modelIds").add("gpt-next");
            var imported = node(catalog.importConnection(actor, "openai", add));
            assertEquals(imported, node(catalog.importConnection(actor, "openai", add)));
            assertEquals(2, calls.get());
            String deploymentId = imported.at("/deploymentIds/0").asText();
            var deployment = r.get(actor, "deployment", deploymentId);
            assertEquals("gpt-next", deployment.at("/config/model").asText());
            assertEquals(131072, deployment.at("/config/contextWindow").asInt());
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
            assertFalse(media.path("config").has("contextWindow"));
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
