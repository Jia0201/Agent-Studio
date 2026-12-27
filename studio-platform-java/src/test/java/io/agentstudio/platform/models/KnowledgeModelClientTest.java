package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.model.ModelGateway;
import io.agentstudio.contracts.model.ModelGatewayFactory;
import io.agentstudio.modelgateway.http.LoopbackFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.knowledge.KnowledgeModels;
import io.agentstudio.platform.knowledge.KnowledgeModels.Input;
import io.agentstudio.platform.knowledge.KnowledgeModels.Ref;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.function.Executable;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Exercise the scoped resource store and gateway against controlled inference endpoints. */
class KnowledgeModelClientTest {
    private static final String IMAGE =
            "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk"
                    + "+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    private static final String MULTIMODAL =
            "/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding";
    private static final String RERANK = "/api/v1/services/rerank/text-rerank/text-rerank";
    private final ModelConversationsTest f = new ModelConversationsTest();
    private KnowledgeModels models;
    private ObjectNode config;
    private volatile String response;

    @BeforeEach
    void setup() throws Exception {
        f.setup();
        f.resources = new Resources(f.db, new byte[32],
                Set.of(f.base, f.base + "/embeddings", f.base + MULTIMODAL, f.base + RERANK));
        models = KnowledgeModels.platform(f.resources);
        config = f.resources.get(f.actor, "deployment", f.deployment).path("config").deepCopy();
        for (String path : List.of("/embeddings", "/rerank", MULTIMODAL, RERANK)) {
            f.provider.createContext("/v1" + path, exchange -> {
                f.requests.incrementAndGet();
                try (exchange) {
                    f.bodies.add(JSON.readTree(exchange.getRequestBody()));
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
        }
    }

    @AfterEach
    void stop() {
        f.stop();
    }

    private Ref install(String op, String model, String url) throws Exception {
        config.put("model", model);
        var capabilities = config.putObject("capabilities").put("vision", op.equals("chat"));
        capabilities.putArray("operations").add(op);
        var endpoint = config.putObject("endpointConfig").putObject(op)
                .put("adapter", op.equals("rerank") ? "cohere" : "openai");
        if (url != null) endpoint.put("addressMode", "full-url").put("requestUrl", url);
        var item = f.resources.deployment(f.actor, f.deployment, config);
        return new Ref(f.deployment, item.path("revision").asInt());
    }

    @Test
    void gatewayCountsEachModelCallOnceAndDenialNeverFallsBackToDirectHttp() throws Exception {
        var calls = new AtomicLong();
        var limited = new AtomicLong();
        var traffic = ModelGatewayFactory.installed().create(new ModelGateway.Store() {
            public ModelGateway.Policy load() { return new ModelGateway.Policy(0, 0, 1, 5); }
            public ModelGateway.Totals totals() { return new ModelGateway.Totals(0, 0, 0, 0, 0); }
            public void add(ModelGateway.Totals delta) {
                calls.addAndGet(delta.calls());
                limited.addAndGet(delta.limited());
            }
        });
        try (var binding = LoopbackFixture.bind(traffic, f.base)) {
            var docs = List.of(new Input("测试", ""));
            var embedding = install("embedding", "qwen3.7-text-embedding", f.base + "/embeddings");
            response = """
                    {"data":[{"index":0,"embedding":[1,0]}]}
                    """;
            models.embed(f.actor, embedding, docs, true);
            var rerank = install("rerank", "qwen3.7-text-rerank", f.base + RERANK);
            response = """
                    {"output":{"results":[{"index":0,"relevance_score":0.8}]}}
                    """;
            models.rerank(f.actor, rerank, "测试", List.of("候选"));
            var image = install("embedding", "qwen3-vl-embedding", f.base + MULTIMODAL);
            response = """
                    {"output":{"embeddings":[{"index":0,"embedding":[1,0]}]}}
                    """;
            models.embed(f.actor, image, List.of(new Input("", IMAGE)), false);
            var vision = install("chat", "vision", null);
            models.describe(f.actor, vision, IMAGE);
            assertEquals(4, calls.get());
            assertEquals(4, f.requests.get());

            // Occupy the only gateway slot without relying on a minute boundary.
            assertNotNull(traffic.admit());
            try {
                expect("KNOWLEDGE_MODEL_CALL_FAILED", () -> models.describe(f.actor, vision, IMAGE));
                var denied = install("rerank", "qwen3.7-text-rerank", f.base + RERANK);
                expect("KNOWLEDGE_MODEL_CALL_FAILED",
                        () -> models.rerank(f.actor, denied, "测试", List.of("候选")));
                var vector = install("embedding", "qwen3.7-text-embedding", null);
                expect("KNOWLEDGE_MODEL_CALL_FAILED", () -> models.embed(f.actor, vector, docs, true));
                assertEquals(3, limited.get());
                assertEquals(4, f.requests.get());
            } finally {
                traffic.finish(false, -1);
            }
        }
    }

    @Test
    void restoresOriginalIndicesAndChecksDimensions() throws Exception {
        var ref = install("embedding", "vectorizer", null);
        assertTrue(models.options(f.actor).get(0).embedding());
        assertFalse(models.options(f.actor).get(0).multimodal());
        var docs = List.of(new Input("甲", ""), new Input("乙", ""));
        response = """
                {"data":[{"index":1,"embedding":[0.5,0.2]},{"index":0,"embedding":[1,0]}]}
                """;
        var result = models.embed(f.actor, ref, docs, false);
        assertArrayEquals(new float[] {1, 0}, result.get(0));
        assertArrayEquals(new float[] {0.5f, 0.2f}, result.get(1));
        assertEquals(node(List.of("甲", "乙")), f.bodies.get(0).path("input"));
        response = """
                {"data":[{"index":0,"embedding":[0.5]},{"index":1,"embedding":[1,0]}]}
                """;
        expect("KNOWLEDGE_MODEL_RESPONSE", () -> models.embed(f.actor, ref, docs, false));
        response = """
                {"data":[{"index":0,"embedding":[0]},{"index":1,"embedding":[1]}]}
                """;
        expect("KNOWLEDGE_MODEL_RESPONSE", () -> models.embed(f.actor, ref, docs, false));
        expect("KNOWLEDGE_MULTIMODAL_REQUIRED",
                () -> models.embed(f.actor, ref, List.of(new Input("", IMAGE)), false));
        assertEquals(3, f.requests.get());
    }

    @Test
    void rerankRequiresOneScorePerInputAndPreservesOrder() throws Exception {
        var ref = install("rerank", "ranker", null);
        var docs = List.of("甲", "乙");
        response = """
                {"results":[{"index":1,"relevance_score":0.9},{"index":0,"relevance_score":0.1}]}
                """;
        assertArrayEquals(new double[] {0.1, 0.9}, models.rerank(f.actor, ref, "主题", docs));
        assertEquals("主题", f.bodies.get(0).path("query").asText());
        assertEquals(2, f.bodies.get(0).path("top_n").asInt());
        response = """
                {"results":[{"index":1,"relevance_score":0.7}]}
                """;
        expect("KNOWLEDGE_MODEL_RESPONSE", () -> models.rerank(f.actor, ref, "主题", docs));
        response = """
                {"results":[{"index":0,"relevance_score":0.1},{"index":0,"relevance_score":0.2}]}
                """;
        expect("KNOWLEDGE_MODEL_RESPONSE", () -> models.rerank(f.actor, ref, "主题", docs));
    }

    @Test
    void nativeMultimodalAndTextRerankUseTheConfiguredEndpoint() throws Exception {
        var ref = install("embedding", "qwen3-vl-embedding", f.base + MULTIMODAL);
        assertTrue(models.options(f.actor).get(0).multimodal());
        response = """
                {"output":{"embeddings":[{"index":0,"embedding":[1,0.25]}]}}
                """;
        var result = models.embed(f.actor, ref, List.of(new Input("摘要", IMAGE)), false);
        assertArrayEquals(new float[] {1, 0.25f}, result.get(0));
        var body = f.bodies.get(0);
        assertTrue(body.at("/parameters/enable_fusion").asBoolean());
        assertEquals("摘要", body.at("/input/contents/0/text").asText());
        assertEquals(IMAGE, body.at("/input/contents/1/image").asText());
        models.embed(f.actor, ref, List.of(new Input("检索", "")), true);
        assertEquals("检索", f.bodies.get(1).at("/input/contents/0/text").asText());
        var rank = install("rerank", "gte-rerank-v2", f.base + RERANK);
        response = """
                {"output":{"results":[{"index":0,"relevance_score":0.9}]}}
                """;
        assertArrayEquals(new double[] {0.9}, models.rerank(f.actor, rank, "问题", List.of("答案")));
        assertEquals("答案", f.bodies.get(2).at("/input/documents/0").asText());
        assertEquals("问题", f.bodies.get(2).at("/input/query").asText());
        assertEquals(1, f.bodies.get(2).at("/parameters/top_n").asInt());
    }

    @Test
    void visionUsesInlineInputOnlyAndHidesProviderErrors() throws Exception {
        var textOnly = models.options(f.actor).get(0);
        assertTrue(textOnly.chat());
        assertFalse(textOnly.vision());
        expect("KNOWLEDGE_MODEL_UNAVAILABLE", () -> models.describe(
                f.actor, new Ref(textOnly.id(), textOnly.version()), IMAGE));
        var ref = install("chat", "vision", null);
        assertTrue(models.options(f.actor).get(0).vision());
        expect("KNOWLEDGE_MODEL_INPUT", () -> models.describe(f.actor, ref, "https://example.org/image"));
        expect("KNOWLEDGE_MODEL_INPUT", () -> models.describe(f.actor, ref, "data:image/png;base64,AA=="));
        assertEquals("hello", models.describe(f.actor, ref, IMAGE));
        assertEquals(IMAGE, f.bodies.get(0).at("/messages/0/content/1/image_url/url").asText());
        f.behavior = "http-error";
        expect("KNOWLEDGE_MODEL_CALL_FAILED", () -> models.describe(f.actor, ref, IMAGE));
        assertEquals(2, f.requests.get());
    }

    @Test
    void stalePinsForeignActorsRevocationAndDifferentOriginsNeverReachNetwork() throws Exception {
        var old = install("embedding", "vectorizer", null);
        var ref = install("embedding", "changed", null);
        var docs = List.of(new Input("甲", ""));
        expect("KNOWLEDGE_MODEL_CHANGED", () -> models.embed(f.actor, old, docs, true));
        var stranger = new Accounts.Actor(f.actor.userId(), f.actor.spaceId(), id(), "owner",
                "owner", true, null, "", "", "");
        expect("KNOWLEDGE_MODEL_UNAVAILABLE", () -> models.embed(stranger, ref, docs, true));
        var crossOrigin = install("embedding", "changed", "https://example.org/embeddings");
        assertTrue(models.options(f.actor).isEmpty());
        expect("KNOWLEDGE_MODEL_UNAVAILABLE", () -> models.embed(f.actor, crossOrigin, docs, true));
        var revoked = install("embedding", "vectorizer", null);
        f.resources.credential(f.actor, config.get("credentialId").asText(), node(Map.of("revoke", true)));
        assertTrue(models.options(f.actor).isEmpty());
        expect("KNOWLEDGE_MODEL_UNAVAILABLE", () -> models.embed(f.actor, revoked, docs, true));
        assertEquals(0, f.requests.get());
    }

    private static void expect(String code, Executable action) {
        var error = assertThrows(Failure.class, action);
        assertEquals(code, error.getMessage());
    }
}
