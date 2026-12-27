package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.*;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class ModelConversationsTest {
    Jdbc db;
    Accounts accounts;
    Accounts.Actor actor;
    Resources resources;
    ModelConversations models;
    HttpServer provider;
    ExecutorService providerThreads;
    String base, deployment;
    AtomicInteger requests = new AtomicInteger();
    List<JsonNode> bodies = new CopyOnWriteArrayList<>();
    CountDownLatch release;
    volatile String behavior = "ok";

    @BeforeEach
    void setup() throws Exception {
        db = ModelDatabaseFixture.install();
        accounts = new Accounts(db, true);
        var ids = accounts.bootstrap("19900000002", "Controlled-model-password-2026", "模型测试");
        String token = Passwords.token();
        long now = System.currentTimeMillis();
        db.tx(
                c ->
                        update(
                                c,
                                "INSERT INTO studio_auth_session_view"
                                    + " (token_hash,user_id,space_id,expires_at,last_seen,revoked)"
                                    + " VALUES (?,?,?,?,?,FALSE)",
                                Passwords.digest(token),
                                ids.get("userId"),
                                ids.get("workspaceId"),
                                now + 3_600_000,
                                now));
        actor = accounts.authenticate(token);
        assertNotNull(actor);
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        providerThreads = Executors.newCachedThreadPool();
        provider.setExecutor(providerThreads);
        provider.createContext(
                "/v1/chat/completions",
                x -> {
                    requests.incrementAndGet();
                    try {
                        bodies.add(ConfigurationStore.JSON.readTree(x.getRequestBody()));
                        if (behavior.equals("http-error")) {
                            x.sendResponseHeaders(429, 0);
                            x.getResponseBody().close();
                            return;
                        }
                        x.getResponseHeaders().set("Content-Type", "text/event-stream");
                        x.sendResponseHeaders(200, 0);
                        var out = x.getResponseBody();
                        out.write(
                                "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\n"
                                        .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        if (release != null) release.await(5, TimeUnit.SECONDS);
                        if (!behavior.equals("truncated"))
                            out.write(
                                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":0,\"completion_tokens\":1,\"total_tokens\":1}}\n\ndata: [DONE]\n\n"
                                            .getBytes(StandardCharsets.UTF_8));
                        out.close();
                    } catch (Exception ignored) {
                        x.close();
                    }
                });
        provider.start();
        base = "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1";
        resources = new Resources(db, new byte[32], Set.of(base));
        models = new ModelConversations(resources);
        var connection =
                node(
                        resources.customConnection(
                                actor,
                                node(
                                        Map.of(
                                                "name",
                                                "Controlled provider",
                                                "protocol",
                                                "openai",
                                                "baseUrl",
                                                base,
                                                "credentialAlias",
                                                "Controlled",
                                                "apiKey",
                                                "controlled-test-secret"))));
        deployment =
                resources
                        .deployment(
                                actor,
                                null,
                                node(
                                        Map.of(
                                                "name",
                                                "Controlled chat",
                                                "providerId",
                                                connection.path("providerId").asText(),
                                                "credentialId",
                                                connection.path("credentialId").asText(),
                                                "model",
                                                "controlled-chat",
                                                "capabilities",
                                                Map.of(
                                                        "operations",
                                                        List.of("chat"),
                                                        "parameters",
                                                        List.of("temperature", "top_p", "system"),
                                                        "cancel",
                                                        false,
                                                        "vision",
                                                        false),
                                                "parameters",
                                                Map.of(),
                                                "endpointConfig",
                                                Map.of())))
                        .path("id")
                        .asText();
    }

    @AfterEach
    void stop() {
        if (release != null) release.countDown();
        models.close();
        provider.stop(0);
        providerThreads.shutdownNow();
    }

    JsonNode input(boolean dual) {
        var b =
                ModelConversations.object()
                        .put("idempotencyKey", id())
                        .put("mode", "conversation")
                        .put("operation", "chat")
                        .put("input", "你好");
        var v = b.putArray("variants");
        v.add(
                node(
                        Map.of(
                                "deploymentId",
                                deployment,
                                "side",
                                "A",
                                "parameters",
                                Map.of("temperature", 0, "top_p", 0))));
        if (dual)
            v.add(
                    node(
                            Map.of(
                                    "deploymentId",
                                    deployment,
                                    "side",
                                    "B",
                                    "parameters",
                                    Map.of("temperature", 0))));
        return b;
    }

    JsonNode done(String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        JsonNode v;
        do {
            v = models.get(actor, id);
            if (!ModelConversations.ACTIVE.contains(v.path("status").asText())) return v;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("run not terminal: " + v.path("status"));
    }

    @Test
    void providerBaseSkipsSavedDefaultsForBothSidesAndPreservesExplicitZeroes() throws Exception {
        resources.updateModel(actor, deployment, node(Map.of("parameters", Map.of("top_p", 0.75))));
        var view = node(resources.parameterSettings(actor, deployment, "chat"));
        resources.parameterDefaults(actor, deployment, node(Map.of(
                "operation", "chat",
                "expectedDefinitionVersion", view.path("parameterDefinitionVersion").asLong(),
                "settings", Map.of("temperature", Map.of("mode", "custom", "value", 0.6)))));

        var trial = ((ObjectNode) input(true)).put("parameterBase", "provider-default");
        ((ObjectNode) trial.at("/variants/0")).remove("parameters");
        var sideB = (ObjectNode) trial.at("/variants/1");
        sideB.putObject("parameterSettings").putObject("top_p").put("mode", "custom").put("value", 0);
        var prompt = resources.prompt(actor, null, node(Map.of(
                "name", "Trial", "supportedOperations", List.of("system"), "content", "Trial prompt")));
        sideB.putObject("systemPromptTemplate").put("templateId", prompt.path("id").asText())
                .put("templateVersion", 1);
        var runs = models.submit(actor, trial);
        assertEquals(2, runs.size());
        for (var run : runs) {
            var finished = done(run.path("id").asText());
            assertEquals("succeeded", finished.path("status").asText());
            var snapshot = finished.path("snapshot");
            if ("A".equals(run.path("side").asText())) {
                assertTrue(snapshot.path("parameters").isEmpty());
                assertTrue(snapshot.path("parameterSettings").isEmpty());
            } else {
                assertEquals(0.0, snapshot.at("/parameters/temperature").asDouble(-1));
                assertEquals(0.0, snapshot.at("/parameters/top_p").asDouble(-1));
            }
        }
        assertEquals(2, bodies.size());
        assertTrue(bodies.stream().anyMatch(b -> !b.has("temperature") && !b.has("top_p")));
        assertTrue(bodies.stream().anyMatch(b ->
                b.path("temperature").asDouble(-1) == 0 && b.path("top_p").asDouble(-1) == 0
                        && "Trial prompt".equals(b.at("/messages/0/content").textValue())));

        // An older client still inherits both defaults, and the trial did not change either.
        var legacy = input(false);
        ((ObjectNode) legacy.at("/variants/0")).remove("parameters");
        var result = done(models.submit(actor, legacy).get(0).path("id").asText());
        assertEquals("succeeded", result.path("status").asText());
        assertEquals(0.6, bodies.get(2).path("temperature").asDouble());
        assertEquals(0.75, bodies.get(2).path("top_p").asDouble());
    }

    @Test
    void rejectsInvalidParameterBaseBeforeDispatch() throws Exception {
        for (var value : List.of("inherit", "", "provider-default ", false, 1, Map.of())) {
            var request = (ObjectNode) input(false);
            request.set("parameterBase", node(value));
            var failure = assertThrows(ConfigurationStore.Failure.class,
                    () -> models.submit(actor, request));
            assertEquals(400, failure.status);
            assertEquals("INVALID_PARAMETER_BASE", failure.getMessage());
        }
        var request = ((ObjectNode) input(false)).putNull("parameterBase");
        assertEquals("INVALID_PARAMETER_BASE", assertThrows(ConfigurationStore.Failure.class,
                () -> models.submit(actor, request)).getMessage());
        assertEquals(0, requests.get());
    }

    @Test
    void realHttpDualZeroIdempotencyHistoryAndIsolation() throws Exception {
        var input = input(true);
        var runs = models.submit(actor, input);
        assertEquals(2, runs.size());
        for (var run : runs) {
            var v = done(run.path("id").asText());
            assertEquals("succeeded", v.path("status").asText());
            assertEquals("hello", v.path("text").asText());
            assertEquals("0", v.path("usage").path("inputTokens").asText());
            assertFalse(v.toString().contains("controlled-test-secret"));
        }
        assertEquals(2, requests.get());
        assertEquals(0, bodies.get(0).path("temperature").asInt(-1));
        assertEquals(runs.get(0).path("id"), models.submit(actor, input).get(0).path("id"));
        assertEquals(2, requests.get());
        var linked =
                db.read(
                        c ->
                                rows(
                                        c,
                                        "SELECT t.run_id,r.attempt_id FROM studio_model_turn_run t"
                                            + " JOIN studio_model_run r ON r.model_run_id=t.run_id"
                                            + " JOIN studio_model_binding b ON b.run_id=t.run_id"
                                            + " JOIN studio_model_attempt a ON a.run_id=t.run_id"
                                            + " AND a.attempt_id=r.attempt_id WHERE t.request_key=?"
                                            + " ORDER BY t.ordinal_no",
                                        input.path("idempotencyKey").asText()));
        assertEquals(runs.size(), linked.size());
        for (int i = 0; i < runs.size(); i++) {
            assertEquals(runs.get(i).path("id").asText(), text(linked.get(i), "run_id"));
            assertEquals(runs.get(i).path("attemptId").asText(), text(linked.get(i), "attempt_id"));
        }
        var conflict = input.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) conflict).put("input", "changed");
        assertEquals(
                409,
                assertThrows(ConfigurationStore.Failure.class, () -> models.submit(actor, conflict))
                        .status);
        var second = (com.fasterxml.jackson.databind.node.ObjectNode) input(false);
        second.put("conversationId", runs.get(0).path("conversationId").asText());
        var next = models.submit(actor, second).get(0);
        assertEquals("succeeded", done(next.path("id").asText()).path("status").asText());
        assertEquals(3, bodies.get(2).path("messages").size());
        var events = models.events(actor, next.path("id").asText(), 0);
        assertFalse(events.isEmpty());
        assertTrue(
                models.events(
                                actor,
                                next.path("id").asText(),
                                events.get(events.size() - 1).path("id").asLong())
                        .isEmpty());
        var other =
                new Accounts.Actor(
                        "other",
                        actor.spaceId(),
                        actor.tenantId(),
                        "member",
                        "member",
                        false,
                        "",
                        "Other",
                        "",
                        "Space");
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> models.get(other, next.path("id").asText()))
                        .status);
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> models.events(other, next.path("id").asText(), 0));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> models.conversation(other, next.path("conversationId").asText()));
    }

    @Test
    void streamWithoutTerminalMarkerRemainsUnknownAndNeverRetries() throws Exception {
        behavior = "truncated";
        var id = models.submit(actor, input(false)).get(0).path("id").asText();
        assertEquals("submitting_unknown", done(id).path("status").asText());
        assertEquals(1, requests.get());
    }

    @Test
    void providerHttpErrorIsFailureAndNewTurnCanRun() throws Exception {
        behavior = "http-error";
        var r = models.submit(actor, input(false)).get(0);
        assertEquals("failed", done(r.path("id").asText()).path("status").asText());
        behavior = "ok";
        var next = (com.fasterxml.jackson.databind.node.ObjectNode) input(false);
        next.put("conversationId", r.path("conversationId").asText());
        assertEquals(
                "succeeded",
                done(models.submit(actor, next).get(0).path("id").asText())
                        .path("status")
                        .asText());
    }

    @Test
    void cancelFencesLateProviderSuccess() throws Exception {
        release = new CountDownLatch(1);
        var id = models.submit(actor, input(false)).get(0).path("id").asText();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (requests.get() == 0 && System.nanoTime() < until) Thread.sleep(10);
        models.cancel(actor, id);
        release.countDown();
        assertEquals("cancelled", done(id).path("status").asText());
        Thread.sleep(50);
        assertEquals("cancelled", models.get(actor, id).path("status").asText());
    }

    @Test
    void resourceRevisionFrozenAndRestartDoesNotReplay() throws Exception {
        release = new CountDownLatch(1);
        var id = models.submit(actor, input(false)).get(0).path("id").asText();
        var original = models.get(actor, id).path("snapshot");
        resources.parameterDefaults(
                actor,
                deployment,
                node(
                        Map.of(
                                "operation",
                                "chat",
                                "expectedDefinitionVersion",
                                1,
                                "settings",
                                Map.of("temperature", Map.of("mode", "custom", "value", 0.6)))));
        assertEquals(original, models.get(actor, id).path("snapshot"));
        var other = new ModelConversations(resources);
        try {
            other.recover();
            assertEquals("submitting_unknown", models.get(actor, id).path("status").asText());
            release.countDown();
            Thread.sleep(50);
            assertEquals("submitting_unknown", models.get(actor, id).path("status").asText());
        } finally {
            other.close();
        }
    }

    @Test
    void explicitRetryKeepsAttemptEvidenceAndUnknownCannotRetry() throws Exception {
        behavior = "http-error";
        String run = models.submit(actor, input(false)).get(0).path("id").asText();
        String original = done(run).path("attemptId").asText();
        behavior = "ok";
        models.retry(actor, run);
        var done = done(run);
        assertEquals("succeeded", done.path("status").asText());
        assertEquals(2, done.path("attempts").size());
        assertEquals(original, done.path("attempts").get(0).path("id").asText());
        assertEquals("failed", done.path("attempts").get(0).path("status").asText());
        behavior = "truncated";
        String unknown = models.submit(actor, input(false)).get(0).path("id").asText();
        assertEquals("submitting_unknown", done(unknown).path("status").asText());
        assertEquals("hello", models.get(actor, unknown).path("text").asText());
        assertThrows(ConfigurationStore.Failure.class, () -> models.retry(actor, unknown));
    }

    @Test
    void cancelledAttemptCannotOverwriteItsExplicitRetry() throws Exception {
        release = new CountDownLatch(1);
        var original = models.submit(actor, input(false)).get(0);
        String run = original.path("id").asText(), oldAttempt = original.path("attemptId").asText();
        models.cancel(actor, run);
        var retried = models.retry(actor, run);
        assertNotEquals(oldAttempt, retried.path("attemptId").asText());
        models.progress(actor, run, oldAttempt, "stale-output");
        models.finish(actor, run, oldAttempt, "failed", "LATE_OLD_ATTEMPT", null, null);
        assertNotEquals("failed", models.get(actor, run).path("status").asText());
        release.countDown();
        var finalRun = done(run);
        assertEquals("succeeded", finalRun.path("status").asText());
        assertEquals("hello", finalRun.path("text").asText());
        assertEquals("cancelled", finalRun.path("attempts").get(0).path("status").asText());
    }

    @Test
    void completedDualBranchCanExplicitlyRerunWithoutChangingSnapshot() throws Exception {
        var runs = models.submit(actor, input(true));
        for (var run : runs) done(run.path("id").asText());
        var first = runs.get(0);
        models.retry(actor, first.path("id").asText());
        var rerun = done(first.path("id").asText());
        assertEquals("succeeded", rerun.path("status").asText());
        assertEquals(2, rerun.path("attempts").size());
        assertEquals(first.path("snapshot"), rerun.path("snapshot"));
    }

    @Test
    void plainAndLegacyPromptsCanBeUsedAcrossScenesWithoutLosingPlaceholders() throws Exception {
        String text = "保留 {{order}} 和 {{unknown}}";
        var plain = resources.prompt(actor, null, node(Map.of("name", "通用模板", "content", text)));
        assertTrue(plain.path("variables").isEmpty());
        var legacy = resources.prompt(actor, null, node(Map.of(
                "name", "旧模板", "content", text, "supportedOperations", List.of("image"))));
        for (var prompt : List.of(plain, legacy)) {
            var submission = (com.fasterxml.jackson.databind.node.ObjectNode) input(false);
            submission.put("input", text);
            submission.set("promptTemplate", node(Map.of(
                    "templateId", prompt.path("id").asText(), "templateVersion", 1)));
            var run = models.submit(actor, submission).get(0);
            assertEquals(text, done(run.path("id").asText()).path("snapshot").path("renderedPrompt").asText());
        }
    }

    @Test
    void templateAndExperimentReplayUseFrozenVersions() throws Exception {
        var prompt =
                resources.prompt(
                        actor,
                        null,
                        node(
                                Map.of(
                                        "name",
                                        "Greeting",
                                        "content",
                                        "Hello {{name}}",
                                        "supportedOperations",
                                        List.of("chat"),
                                        "variables",
                                        List.of(
                                                Map.of(
                                                        "name",
                                                        "name",
                                                        "required",
                                                        true,
                                                        "defaultValue",
                                                        "",
                                                        "displayName",
                                                        "Name",
                                                        "description",
                                                        "")),
                                        "category",
                                        "General",
                                        "description",
                                        "",
                                        "tags",
                                        List.of())));
        var submission = (com.fasterxml.jackson.databind.node.ObjectNode) input(false);
        submission.put("input", "Hello $&");
        submission.set(
                "promptTemplate",
                node(
                        Map.of(
                                "templateId",
                                prompt.path("id").asText(),
                                "templateVersion",
                                1,
                                "variables",
                                Map.of("name", "$&"))));
        var run = models.submit(actor, submission).get(0);
        var first = done(run.path("id").asText());
        assertEquals("Hello $&", first.path("snapshot").path("renderedPrompt").asText());
        var saved =
                node(
                        models.experiment(
                                actor,
                                node(
                                        Map.of(
                                                "name",
                                                "Frozen",
                                                "snapshot",
                                                submission,
                                                "runIds",
                                                List.of(run.path("id").asText())))));
        resources.parameterDefaults(
                actor,
                deployment,
                node(
                        Map.of(
                                "operation",
                                "chat",
                                "expectedDefinitionVersion",
                                1,
                                "settings",
                                Map.of("temperature", Map.of("mode", "custom", "value", 1)))));
        var replay = (com.fasterxml.jackson.databind.node.ObjectNode) submission.deepCopy();
        replay.put("idempotencyKey", id())
                .put("experimentId", saved.path("id").asText())
                .put("mode", "experiment");
        var rerun = done(models.submit(actor, replay).get(0).path("id").asText());
        assertEquals(first.path("snapshot"), rerun.path("snapshot"));
        assertEquals("succeeded", rerun.path("status").asText());
    }

    @Test
    void anthropicAndResponsesRequireActualTerminalAndPreserveZero() throws Exception {
        var deltas = new StringBuilder();
        var sink =
                new ModelProvider.Sink() {
                    public void call(okhttp3.Call c) {}

                    public void delta(String s) {
                        deltas.append(s);
                    }

                    public void usage(JsonNode u) {}
                };
        assertFalse(
                ModelProvider.frame(
                        "{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"A\"}}",
                        "anthropic",
                        sink));
        assertTrue(ModelProvider.frame("{\"type\":\"message_stop\"}", "anthropic", sink));
        assertFalse(
                ModelProvider.frame(
                        "{\"type\":\"response.output_text.delta\",\"delta\":\"B\"}",
                        "openai-responses",
                        sink));
        assertTrue(
                ModelProvider.frame(
                        "{\"type\":\"response.completed\",\"response\":{}}",
                        "openai-responses",
                        sink));
        assertEquals("AB", deltas.toString());
    }
}
