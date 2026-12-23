package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Real controlled embeddings/rerank endpoints, never a chat surrogate. */
class ModelStructuredExecutionTest {
    ModelConversationsTest f;
    String rerank;
    AtomicInteger calls = new AtomicInteger();
    List<JsonNode> bodies = new CopyOnWriteArrayList<>();
    volatile String behavior = "ok";
    volatile CountDownLatch hold;

    @BeforeEach
    void setup() throws Exception {
        f = new ModelConversationsTest();
        f.setup();
        var config =
                (ObjectNode)
                        f.resources
                                .get(f.actor, "deployment", f.deployment)
                                .path("config")
                                .deepCopy();
        config.putObject("capabilities").set("operations", node(List.of("embedding")));
        ((ObjectNode) config.path("capabilities")).set("parameters", node(List.of("dimensions")));
        f.resources.deployment(f.actor, f.deployment, config);
        var connection =
                node(
                        f.resources.customConnection(
                                f.actor,
                                node(
                                        Map.of(
                                                "name",
                                                "Controlled ranker",
                                                "protocol",
                                                "cohere",
                                                "baseUrl",
                                                f.base,
                                                "credentialAlias",
                                                "test",
                                                "apiKey",
                                                "controlled-rerank-secret"))));
        rerank =
                f.resources
                        .deployment(
                                f.actor,
                                null,
                                node(
                                        Map.of(
                                                "name",
                                                "Controlled rerank",
                                                "providerId",
                                                connection.path("providerId").asText(),
                                                "credentialId",
                                                connection.path("credentialId").asText(),
                                                "model",
                                                "controlled-rerank",
                                                "capabilities",
                                                Map.of(
                                                        "operations",
                                                        List.of("rerank"),
                                                        "parameters",
                                                        List.of("top_n")),
                                                "parameters",
                                                Map.of(),
                                                "endpointConfig",
                                                Map.of())))
                        .path("id")
                        .asText();
        f.provider.createContext("/v1/embeddings", this::respond);
        f.provider.createContext("/v1/rerank", this::respond);
    }

    void respond(HttpExchange x) {
        calls.incrementAndGet();
        try {
            var body = ConfigurationStore.JSON.readTree(x.getRequestBody());
            bodies.add(body);
            if (hold != null) hold.await(5, TimeUnit.SECONDS);
            if (behavior.equals("error")) {
                x.sendResponseHeaders(429, -1);
                return;
            }
            var response = ModelConversations.object();
            if (x.getRequestURI().getPath().endsWith("rerank")) {
                response.putArray("results")
                        .addObject()
                        .put("index", behavior.equals("index") ? 99 : 1)
                        .put("relevance_score", 0);
                response.putObject("meta").putObject("billed_units").put("input_tokens", 0);
                if (behavior.equals("duplicate"))
                    ((com.fasterxml.jackson.databind.node.ArrayNode) response.get("results"))
                            .add(response.at("/results/0").deepCopy());
            } else {
                var data = response.putArray("data");
                for (int i = body.path("input").size() - 1; i >= 0; i--) {
                    var entry =
                            data.addObject()
                                    .put(
                                            "index",
                                            behavior.equals("index")
                                                    ? 999
                                                    : behavior.equals("duplicate") ? 0 : i);
                    entry.putArray("embedding").add(i == 0 ? 0 : 1).add(0);
                    if (behavior.equals("dimensions"))
                        ((com.fasterxml.jackson.databind.node.ArrayNode) entry.get("embedding"))
                                .add(1);
                    if (behavior.equals("nonnumeric"))
                        ((com.fasterxml.jackson.databind.node.ArrayNode) entry.get("embedding"))
                                .set(0, node("bad"));
                }
                response.putObject("usage")
                        .put("prompt_tokens", 0)
                        .put("total_tokens", 0)
                        .put("access_token", "controlled-test-secret");
            }
            if (behavior.equals("missing")) {
                response.remove("usage");
                response.remove("meta");
            }
            String text = behavior.equals("truncated") ? "{\"data\":[" : response.toString();
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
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

    ObjectNode input(String op, boolean dual) {
        var input =
                ModelConversations.object()
                        .put("idempotencyKey", id())
                        .put("mode", "experiment")
                        .put("operation", op)
                        .put("input", op.equals("embedding") ? "first\n\nsecond" : "question");
        if (op.equals("rerank"))
            input.set("documents", node(List.of("document one", "document two")));
        var variants = input.putArray("variants");
        variants.addObject()
                .put("side", "A")
                .put("deploymentId", op.equals("embedding") ? f.deployment : rerank)
                .set(
                        "parameters",
                        node(
                                op.equals("embedding")
                                        ? Map.of("dimensions", 2)
                                        : Map.of("top_n", 1)));
        if (dual) {
            variants.add(variants.get(0).deepCopy());
            ((ObjectNode) variants.get(1)).put("side", "B");
        }
        return input;
    }

    JsonNode run(ObjectNode body) throws Exception {
        return f.done(f.models.submit(f.actor, body).get(0).path("id").asText());
    }

    void waiting() throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (calls.get() == 0 && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(calls.get() > 0);
    }

    @Test
    void embeddingTrialOmitsSavedDimensionsUnlessExplicitlyRequested() throws Exception {
        f.resources.parameterDefaults(f.actor, f.deployment, node(Map.of(
                "operation", "embedding",
                "expectedDefinitionVersion", 2,
                "settings", Map.of("dimensions", Map.of("mode", "custom", "value", 3)))));
        var request = input("embedding", false).put("parameterBase", "provider-default");
        ((ObjectNode) request.at("/variants/0")).remove("parameters");
        var result = run(request);
        assertEquals("succeeded", result.path("status").asText());
        assertFalse(bodies.get(0).has("dimensions"));
        assertEquals(2, result.at("/result/dimensions").asInt());
        assertEquals("succeeded", run(input("embedding", false)
                .put("parameterBase", "provider-default")).path("status").asText());
        assertEquals(2, bodies.get(1).path("dimensions").asInt());
    }

    @Test
    void embeddingsSendArraySortIndicesPreserveZeroAndIdempotency() throws Exception {
        var input = input("embedding", true);
        var queued = f.models.submit(f.actor, input);
        for (var initial : queued) {
            var done = f.done(initial.path("id").asText());
            assertEquals("succeeded", done.path("status").asText(), done.toString());
            assertEquals(2, done.at("/result/dimensions").asInt());
            assertEquals(node(List.of("first", "second")), done.at("/result/inputs"));
            assertEquals(0, done.at("/result/vectors/0/0").asInt(-1));
            assertTrue(done.at("/result/similarity/0/0").isNull());
            assertEquals(1, done.at("/result/similarity/1/1").asDouble());
            assertEquals("0", done.at("/usage/inputTokens").asText());
            assertEquals("0", done.at("/usage/totalTokens").asText());
            assertFalse(done.toString().contains("controlled-test-secret"));
            assertTrue(done.path("text").asText().isEmpty());
            assertTrue(
                    f.models.events(f.actor, done.path("id").asText(), 0).stream()
                            .noneMatch(e -> e.path("type").asText().equals("output")));
        }
        assertEquals(2, calls.get());
        assertEquals(0, f.requests.get());
        f.models.submit(f.actor, input);
        assertEquals(2, calls.get());
        assertFalse(bodies.get(0).has("messages"));
        assertFalse(bodies.get(0).has("stream"));
        assertEquals(2, bodies.get(0).path("dimensions").asInt());
    }

    @Test
    void rerankUsesOriginalDocumentByIndexNotUntrustedReturnedText() throws Exception {
        var done = run(input("rerank", false));
        assertEquals("succeeded", done.path("status").asText(), done.toString());
        assertEquals("document two", done.at("/result/0/document").asText());
        assertEquals(0, done.at("/result/0/score").asDouble(-1));
        assertEquals("0", done.at("/usage/inputTokens").asText());
        assertEquals("question", bodies.get(0).path("query").asText());
        assertEquals(1, bodies.get(0).path("top_n").asInt());
        assertEquals(0, f.requests.get());
    }

    @Test
    void missingUsageRemainsUnknownInsteadOfZero() throws Exception {
        behavior = "missing";
        for (String op : List.of("embedding", "rerank")) {
            var done = run(input(op, false));
            assertEquals("succeeded", done.path("status").asText());
            assertTrue(done.path("usage").isNull());
        }
    }

    @Test
    void malformedDimensionsIndicesDuplicateOrValuesFailExplicitly() throws Exception {
        for (String invalid : List.of("index", "duplicate", "dimensions", "nonnumeric")) {
            behavior = invalid;
            var done = run(input("embedding", false));
            assertEquals("failed", done.path("status").asText(), done.toString());
            assertTrue(done.path("error").asText().startsWith("EMBEDDING_"));
        }
        behavior = "index";
        assertEquals("RERANK_RESULT_INVALID", run(input("rerank", false)).path("error").asText());
        behavior = "duplicate";
        assertEquals("RERANK_RESULT_INVALID", run(input("rerank", false)).path("error").asText());
    }

    @Test
    void truncatedResponseUnknownCannotRetryOrAutomaticallyReplay() throws Exception {
        behavior = "truncated";
        var done = run(input("embedding", false));
        assertEquals("submitting_unknown", done.path("status").asText());
        assertEquals("MODEL_STRUCTURED_RESULT_UNKNOWN", done.path("error").asText());
        assertEquals(
                "MODEL_RETRY_UNSAFE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.models.retry(f.actor, done.path("id").asText()))
                        .getMessage());
        assertEquals(1, calls.get());
    }

    @Test
    void invalidDocumentsAndParameterBoundsRejectBeforeProviderCall() throws Exception {
        for (JsonNode docs :
                List.of(node(List.of()), node(List.of("")), node(List.of(1)), node("not-array"))) {
            var input = input("embedding", false);
            input.set("documents", docs);
            assertEquals(
                    "INVALID_DOCUMENTS",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> f.models.submit(f.actor, input))
                            .getMessage());
        }
        var rank = input("rerank", false);
        ((ObjectNode) rank.at("/variants/0/parameters")).put("top_n", 3);
        assertEquals(
                "RERANK_TOP_N_EXCEEDED",
                assertThrows(ConfigurationStore.Failure.class, () -> f.models.submit(f.actor, rank))
                        .getMessage());
        var zero = input("embedding", false);
        ((ObjectNode) zero.at("/variants/0/parameters")).put("dimensions", 0);
        assertThrows(ConfigurationStore.Failure.class, () -> f.models.submit(f.actor, zero));
        assertEquals(0, calls.get());
    }

    @Test
    void cancellationAndEpochFenceLateStructuredResult() throws Exception {
        hold = new CountDownLatch(1);
        var queued = f.models.submit(f.actor, input("embedding", false)).get(0);
        waiting();
        f.models.cancel(f.actor, queued.path("id").asText());
        hold.countDown();
        Thread.sleep(80);
        assertEquals(
                "cancelled",
                f.models.get(f.actor, queued.path("id").asText()).path("status").asText());
        assertTrue(f.models.get(f.actor, queued.path("id").asText()).path("result").isNull());
        hold = new CountDownLatch(1);
        calls.set(0);
        var next = f.models.submit(f.actor, input("embedding", false)).get(0);
        waiting();
        try (var replacement = new ModelConversations(f.resources)) {
            replacement.recover();
            hold.countDown();
            Thread.sleep(80);
            assertEquals(
                    "submitting_unknown",
                    f.models.get(f.actor, next.path("id").asText()).path("status").asText());
            assertTrue(f.models.get(f.actor, next.path("id").asText()).path("result").isNull());
        }
    }

    @Test
    void frozenExperimentAndOwnerIsolation() throws Exception {
        var input = input("embedding", false);
        var first = run(input);
        var saved =
                node(
                        f.models.experiment(
                                f.actor,
                                node(
                                        Map.of(
                                                "name",
                                                "fixed vectors",
                                                "snapshot",
                                                input,
                                                "runIds",
                                                List.of(first.path("id").asText())))));
        f.resources.parameterDefaults(
                f.actor,
                f.deployment,
                node(
                        Map.of(
                                "operation",
                                "embedding",
                                "expectedDefinitionVersion",
                                2,
                                "settings",
                                Map.of("dimensions", Map.of("mode", "custom", "value", 3)))));
        var replay =
                input.deepCopy()
                        .put("idempotencyKey", id())
                        .put("experimentId", saved.path("id").asText());
        var done = run(replay);
        assertEquals(first.path("snapshot"), done.path("snapshot"));
        assertEquals("succeeded", done.path("status").asText());
        var other =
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
                () -> f.models.get(other, done.path("id").asText()));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> f.models.events(other, done.path("id").asText(), 0));
    }

    @Test
    void stableCosineHandlesVeryLargeFiniteVectorsAndRejectsNonfiniteValues() throws Exception {
        var snapshot = ModelConversations.object();
        snapshot.set("documents", node(List.of("large", "negative")));
        var raw =
                ConfigurationStore.JSON.readTree(
                        "{\"data\":[{\"index\":0,\"embedding\":[1e308,1e308]},{\"index\":1,\"embedding\":[-1e308,-1e308]}]}");
        var result = ModelStructuredProvider.embedding(snapshot, raw);
        assertEquals(-1, result.at("/similarity/0/1").asDouble(), 1e-12);
        assertEquals(1, result.at("/similarity/0/0").asDouble(), 1e-12);
        ((com.fasterxml.jackson.databind.node.ArrayNode) raw.at("/data/0/embedding"))
                .set(
                        0,
                        com.fasterxml.jackson.databind.node.DoubleNode.valueOf(
                                Double.POSITIVE_INFINITY));
        assertEquals(
                "EMBEDDING_VALUE_INVALID",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> ModelStructuredProvider.embedding(snapshot, raw))
                        .getMessage());
    }

    @Test
    void httpErrorAndTimeoutKeepDistinctStates() throws Exception {
        behavior = "error";
        assertEquals("MODEL_HTTP_429", run(input("rerank", false)).path("error").asText());
        behavior = "ok";
        hold = new CountDownLatch(1);
        var config =
                (ObjectNode)
                        f.resources
                                .get(f.actor, "deployment", f.deployment)
                                .path("config")
                                .deepCopy();
        config.putObject("endpointConfig")
                .putObject("embedding")
                .put("adapter", "openai")
                .put("addressMode", "inherit")
                .put("timeoutMs", 1000);
        f.resources.deployment(f.actor, f.deployment, config);
        assertEquals("submitting_unknown", run(input("embedding", false)).path("status").asText());
        assertEquals(2, calls.get());
    }
}
