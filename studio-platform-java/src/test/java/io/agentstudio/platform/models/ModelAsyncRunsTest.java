package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

/** Actual loopback POST/GET/cancel, real fixed snapshots and H2 receipts; no vendor calls. */
class ModelAsyncRunsTest {
    @TempDir Path dir;
    ModelConversationsTest f;
    ModelAssets assets;
    String session;
    byte[] png;
    AtomicInteger submissions = new AtomicInteger(),
            polls = new AtomicInteger(),
            cancels = new AtomicInteger(),
            downloads = new AtomicInteger();
    volatile String state = "PENDING", submitMode = "ok", cancelMode = "ack";
    volatile CountDownLatch submitHold, pollHold;
    Map<String, byte[]> blobs = new ConcurrentHashMap<>();
    AtomicBoolean archiveBroken = new AtomicBoolean();
    List<JsonNode> bodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        f = new ModelConversationsTest();
        f.setup();
        f.resources =
                new Resources(
                        f.db,
                        new byte[32],
                        Set.of(
                                f.base,
                                f.base + "/submit",
                                f.base + "/tasks/test-task",
                                f.base + "/cancel/test-task"));
        f.models.close();
        f.models = new ModelConversations(f.resources, 25, 10000);
        png = ModelAssetsTest.png();
        assets =
                new ModelAssets(
                        f.resources,
                        new ModelAssets.Blobs() {
                            public void put(String key, byte[] body, String mime) {
                                if (archiveBroken.get())
                                    throw new IllegalStateException("controlled-storage-failure");
                                blobs.put(key, body);
                            }

                            public byte[] get(String key) {
                                return blobs.get(key);
                            }
                        },
                        4 * 1024 * 1024,
                        64 * 1024 * 1024,
                        dir.resolve("spool"));
        f.models.setModelAssets(assets);
        session =
                node(f.models.assetSession(f.actor, node(Map.of("kind", "experiment"))))
                        .path("id")
                        .asText();
        var config =
                (ObjectNode)
                        f.resources
                                .get(f.actor, "deployment", f.deployment)
                                .path("config")
                                .deepCopy();
        config.putObject("capabilities")
                .set("operations", node(List.of("image", "image-edit", "video")));
        ((ObjectNode) config.path("capabilities")).set("parameters", node(List.of("n")));
        var endpoints = config.putObject("endpointConfig");
        for (String op : List.of("image", "image-edit", "video"))
            endpoints
                    .putObject(op)
                    .put("adapter", op.equals("video") ? "dashscope-video" : "dashscope-image")
                    .put("addressMode", "full-url")
                    .put("requestUrl", f.base + "/submit")
                    .put("statusUrlTemplate", f.base + "/tasks/{taskId}")
                    .put("cancelUrlTemplate", f.base + "/cancel/{taskId}")
                    .put("timeoutMs", 1000);
        f.resources.deployment(f.actor, f.deployment, config);
        f.provider.createContext(
                "/v1/submit",
                x -> {
                    submissions.incrementAndGet();
                    try {
                        bodies.add(ConfigurationStore.JSON.readTree(x.getRequestBody()));
                        if (submitHold != null) submitHold.await(5, TimeUnit.SECONDS);
                        if (submitMode.equals("disconnect")) {
                            x.close();
                            return;
                        }
                        if (submitMode.equals("reject")) {
                            send(x, 429, "{}");
                            return;
                        }
                        send(
                                x,
                                200,
                                "{\"output\":{\"task_id\":\"job_1\",\"task_status\":\"PENDING\"},\"usage\":{\"total_tokens\":0}}");
                    } catch (Exception e) {
                        x.close();
                    }
                });
        f.provider.createContext(
                "/v1/tasks/",
                x -> {
                    polls.incrementAndGet();
                    try {
                        String captured = state;
                        if (pollHold != null) pollHold.await(5, TimeUnit.SECONDS);
                        String id = captured.equals("mismatch") ? "other" : "job_1";
                        var out = ModelConversations.object();
                        var task =
                                out.putObject("output")
                                        .put("task_id", id)
                                        .put("task_status", captured);
                        if (captured.equals("SUCCEEDED"))
                            task.putArray("results").addObject().put("url", f.base + "/output.png");
                        out.putObject("usage").put("total_tokens", 0);
                        send(x, 200, out.toString());
                    } catch (Exception e) {
                        x.close();
                    }
                });
        f.provider.createContext(
                "/v1/cancel/",
                x -> {
                    cancels.incrementAndGet();
                    try {
                        assertEquals(
                                Boolean.TRUE,
                                f.db.read(
                                        c ->
                                                one(
                                                                c,
                                                                "SELECT id FROM studio_value_node"
                                                                    + " WHERE"
                                                                    + " field_name='cancelDispatchAt'")
                                                        != null));
                        if (cancelMode.equals("disconnect")) {
                            x.close();
                            return;
                        }
                        send(x, 200, "{}");
                    } catch (Exception e) {
                        x.close();
                    }
                });
        f.provider.createContext(
                "/v1/output.png",
                x -> {
                    downloads.incrementAndGet();
                    assertNull(x.getRequestHeaders().getFirst("Authorization"));
                    try {
                        x.getResponseHeaders().set("Content-Type", "image/png");
                        x.sendResponseHeaders(200, png.length);
                        x.getResponseBody().write(png);
                    } catch (Exception ignored) {
                    } finally {
                        x.close();
                    }
                });
    }

    static void send(HttpExchange x, int status, String body) throws Exception {
        var data = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(status, data.length);
        x.getResponseBody().write(data);
        x.close();
    }

    @AfterEach
    void close() {
        if (submitHold != null) submitHold.countDown();
        if (pollHold != null) pollHold.countDown();
        if (f != null) f.stop();
    }

    ObjectNode input() {
        var body =
                ModelConversations.object()
                        .put("idempotencyKey", id())
                        .put("mode", "experiment")
                        .put("operation", "image")
                        .put("input", "controlled async generation")
                        .put("assetSessionId", session);
        body.putArray("variants")
                .addObject()
                .put("deploymentId", f.deployment)
                .put("side", "A")
                .putObject("parameters")
                .put("n", 1);
        return body;
    }

    String start(ObjectNode input) throws Exception {
        return f.models.submit(f.actor, input).get(0).path("id").asText();
    }

    static void await(BooleanSupplier condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(condition.getAsBoolean());
    }

    JsonNode done(String run) throws Exception {
        return f.done(run);
    }

    private ObjectNode mediaInput(String operation, String... references) {
        var body = input().put("operation", operation);
        ((ObjectNode) body.at("/variants/0")).remove("parameters");
        body.set("attachments", node(Arrays.asList(references)));
        return body;
    }

    private JsonNode snapshot(ObjectNode body) throws Exception {
        return f.db.read(c -> f.models.snapshot(c, f.actor, body.at("/variants/0"), body, null));
    }

    private void expectRejected(String code, ObjectNode body) {
        var failure = assertThrows(ConfigurationStore.Failure.class, () -> snapshot(body));
        assertEquals(400, failure.status);
        assertEquals(code, failure.getMessage());
    }

    private void legacyWan(String modelId) throws Exception {
        f.db.tx(c -> {
            var model = (ObjectNode) f.resources.get(c, f.actor, "deployment", f.deployment, null, true);
            String providerId = model.path("providerId").asText();
            var provider = (ObjectNode) f.resources.get(c, f.actor, "provider", providerId, null, true);
            provider.put("catalogProviderId", "qwen");
            f.resources.save(c, f.actor, "provider", providerId, provider, provider.path("revision").asLong());
            model.put("catalogModelId", modelId)
                    .put("publicModelVersionId", Passwords.digest(modelId))
                    .put("catalogRevision", "2026-09-27.1")
                    .putObject("parameterContracts");
            ((ObjectNode) model.path("config")).put("model", modelId);
            var caps = (ObjectNode) model.at("/config/capabilities");
            caps.put("vision", false).putArray("operations").add("video");
            caps.putArray("parameters");
            return f.resources.save(c, f.actor, "deployment", f.deployment, model, model.path("revision").asLong());
        });
    }

    @Test
    void wanRequiresOneImageForI2vAndNoneForT2v() throws Exception {
        String first = assets.put(f.actor, session, null, "frame.png", "image/png", png).path("id").asText();
        String second = assets.put(f.actor, session, null, "other.png", "image/png", png).path("id").asText();
        String audio = assets.put(f.actor, session, null, "speech.wav", "audio/wav",
                ModelSpeechProviderTest.wav()).path("id").asText();
        legacyWan("wan2.6-t2v");
        assertTrue(snapshot(mediaInput("video")).path("assetPins").isEmpty());
        expectRejected("VIDEO_REFERENCE_UNSUPPORTED", mediaInput("video", first));
        legacyWan("wan2.6-i2v-flash");
        expectRejected("IMAGE_INPUT_REQUIRED", mediaInput("video"));
        expectRejected("IMAGE_INPUT_REQUIRED", mediaInput("video", audio));
        expectRejected("VIDEO_REFERENCE_LIMIT", mediaInput("video", first, second));
        var accepted = snapshot(mediaInput("video", first));
        assertTrue(accepted.at("/capabilities/vision").asBoolean());
        assertEquals(first, accepted.at("/assetPins/0/id").asText());
        assertEquals(0, submissions.get());
    }

    @Test
    void manualVideoHonorsVisionFlagAndImageEditRequiresSourceImages() throws Exception {
        String frame = assets.put(f.actor, session, null, "frame.png", "image/png", png).path("id").asText();
        expectRejected("IMAGE_GENERATION_ATTACHMENTS_UNSUPPORTED", mediaInput("image", frame));
        expectRejected("IMAGE_INPUT_REQUIRED", mediaInput("image-edit"));
        assertEquals(frame, snapshot(mediaInput("image-edit", frame)).at("/assetPins/0/id").asText());
        expectRejected("VIDEO_REFERENCE_UNSUPPORTED", mediaInput("video", frame));
        var config = (ObjectNode) f.resources.get(f.actor, "deployment", f.deployment).path("config").deepCopy();
        ((ObjectNode) config.path("capabilities")).put("vision", true);
        f.resources.deployment(f.actor, f.deployment, config);
        assertTrue(snapshot(mediaInput("video")).path("assetPins").isEmpty());
        assertEquals(frame, snapshot(mediaInput("video", frame)).at("/assetPins/0/id").asText());
    }

    @Test
    void actualJobPollArchiveFixedZeroAndIdempotency() throws Exception {
        state = "SUCCEEDED";
        var body = input();
        String run = start(body);
        var result = done(run);
        assertEquals("succeeded", result.path("status").asText(), result.toString());
        assertEquals("ready", result.at("/result/assetStatus").asText());
        assertEquals("job_1", result.at("/result/async/jobId").asText());
        assertEquals("0", result.at("/usage/totalTokens").asText());
        assertEquals(1, bodies.get(0).at("/parameters/n").asInt(-1));
        assertEquals(1, submissions.get());
        assertEquals(1, downloads.get());
        assertArrayEquals(png, assets.open(f.actor, result.at("/artifacts/0/id").asText()).bytes());
        assertEquals(run, start(body));
        assertEquals(1, submissions.get());
        int previous = polls.get();
        Thread.sleep(100);
        assertEquals(previous, polls.get());
        assertTrue(f.models.asyncRuns.tasks.isEmpty());
        assertFalse(result.toString().contains("controlled-test-secret"));
        assertFalse(result.toString().contains("/output.png"));
        var events = f.models.events(f.actor, run, 0);
        assertTrue(events.stream().anyMatch(e -> e.path("type").asText().equals("submitted")));
        long last = events.get(events.size() - 1).path("id").asLong();
        assertTrue(f.models.events(f.actor, run, last).isEmpty());
    }

    @Test
    void cancelAckIsNotTerminalAndOnlyDispatchesOnce() throws Exception {
        String run = start(input());
        await(() -> polls.get() > 0);
        var cancelled = f.models.cancel(f.actor, run);
        assertEquals("cancel_requested", cancelled.path("status").asText());
        await(() -> cancels.get() == 1);
        f.models.cancel(f.actor, run);
        Thread.sleep(80);
        assertEquals(1, cancels.get());
        assertEquals("cancel_requested", f.models.get(f.actor, run).path("status").asText());
        state = "CANCELED";
        assertEquals("cancelled", done(run).path("status").asText());
        assertEquals(1, submissions.get());
        assertEquals(0, downloads.get());
    }

    @Test
    void cancellationDuringSubmissionKeepsSinglePostUntilJobKnown() throws Exception {
        submitHold = new CountDownLatch(1);
        String run = start(input());
        await(() -> submissions.get() == 1);
        assertEquals("cancel_requested", f.models.cancel(f.actor, run).path("status").asText());
        assertEquals(0, cancels.get());
        submitHold.countDown();
        await(() -> cancels.get() == 1);
        state = "CANCELED";
        assertEquals("cancelled", done(run).path("status").asText());
        assertEquals(1, submissions.get());
    }

    @Test
    void lostSubmissionHasNoAutomaticRetryOrReadReconcile() throws Exception {
        submitMode = "disconnect";
        String run = start(input());
        assertEquals("submitting_unknown", done(run).path("status").asText());
        assertEquals(
                "MODEL_ASYNC_JOB_UNKNOWN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.models.asyncRuns.reconcile(f.actor, run))
                        .getMessage());
        f.models.close();
        f.models = new ModelConversations(f.resources, 25, 10000);
        f.models.setModelAssets(assets);
        f.models.recover();
        Thread.sleep(80);
        assertEquals(1, submissions.get());
        assertEquals(0, polls.get());
        assertEquals("submitting_unknown", f.models.get(f.actor, run).path("status").asText());
    }

    @Test
    void knownTaskRestartResumesGetAndPreservesSnapshot() throws Exception {
        String run = start(input());
        await(() -> polls.get() > 0);
        var fixed = f.models.get(f.actor, run).path("snapshot");
        f.models.close();
        state = "SUCCEEDED";
        f.models = new ModelConversations(f.resources, 25, 10000);
        f.models.setModelAssets(assets);
        f.models.recover();
        assertEquals("succeeded", done(run).path("status").asText());
        assertEquals(fixed, f.models.get(f.actor, run).path("snapshot"));
        assertEquals(1, submissions.get());
    }

    @Test
    void knownTaskRestartDoesNotResumeForRevokedMember() throws Exception {
        String run = start(input());
        await(() -> polls.get() > 0);
        f.models.close();
        f.db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_org_space_member_view SET enabled=FALSE"
                                        + " WHERE user_id=? AND space_id=?",
                                f.actor.userId(),
                                f.actor.spaceId()));
        state = "SUCCEEDED";
        f.models = new ModelConversations(f.resources, 25, 10000);
        f.models.setModelAssets(assets);
        f.models.recover();
        assertFalse(f.models.asyncRuns.tasks.containsKey(run));
        assertEquals(
                "submitting_unknown",
                f.db.read(
                        c ->
                                text(
                                        one(
                                                c,
                                                "SELECT status FROM studio_model_run_view WHERE"
                                                    + " id=?",
                                                run),
                                        "status")));
        assertEquals(1, submissions.get());
        assertEquals(0, downloads.get());
    }

    @Test
    void uncertainCancelNeverRepeatsAfterRestart() throws Exception {
        cancelMode = "disconnect";
        String run = start(input());
        await(() -> polls.get() > 0);
        f.models.cancel(f.actor, run);
        await(() -> cancels.get() == 1);
        Thread.sleep(40);
        f.models.close();
        f.models = new ModelConversations(f.resources, 25, 10000);
        f.models.setModelAssets(assets);
        f.models.recover();
        state = "CANCELED";
        assertEquals("cancelled", done(run).path("status").asText());
        assertEquals(1, cancels.get());
        assertEquals(1, submissions.get());
    }

    @Test
    void mismatchedJobCannotProduceArtifactAndExplicitReconcileOnlyGets() throws Exception {
        state = "mismatch";
        String run = start(input());
        assertEquals("submitting_unknown", done(run).path("status").asText());
        assertEquals(0, downloads.get());
        assertEquals(3, polls.get());
        state = "SUCCEEDED";
        f.models.asyncRuns.reconcile(f.actor, run);
        assertEquals("succeeded", done(run).path("status").asText());
        assertEquals(1, submissions.get());
    }

    @Test
    void reconcileRejectsClientTaskRebinding() throws Exception {
        String run = start(input());
        await(() -> polls.get() > 0);
        assertEquals(
                "PROVIDER_JOB_CONFLICT",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        f.models.asyncRuns.reconcile(
                                                f.actor,
                                                run,
                                                node(
                                                        Map.of(
                                                                "providerJobId",
                                                                "another_job",
                                                                "ownershipConfirmed",
                                                                true,
                                                                "ownershipEvidence",
                                                                "This cannot authorize another"
                                                                        + " job"))))
                        .getMessage());
        assertEquals(1, submissions.get());
    }

    @Test
    void timeoutPreservesKnownJobAndExplicitReconcileDoesNotSubmit() throws Exception {
        f.models.close();
        f.models = new ModelConversations(f.resources, 25, 200);
        f.models.setModelAssets(assets);
        String run = start(input());
        var unknown = done(run);
        assertEquals("submitting_unknown", unknown.path("status").asText());
        assertEquals("MODEL_ASYNC_TIMEOUT", unknown.path("error").asText());
        assertEquals("job_1", unknown.at("/result/async/jobId").asText());
        state = "SUCCEEDED";
        f.models.asyncRuns.reconcile(f.actor, run);
        assertEquals("succeeded", done(run).path("status").asText());
        assertEquals(1, submissions.get());
    }

    @Test
    void foreignActorCannotReadCancelOrReconcile() throws Exception {
        String run = start(input());
        await(() -> polls.get() > 0);
        var alien =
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
        assertThrows(ConfigurationStore.Failure.class, () -> f.models.get(alien, run));
        assertThrows(ConfigurationStore.Failure.class, () -> f.models.cancel(alien, run));
        assertThrows(
                ConfigurationStore.Failure.class, () -> f.models.asyncRuns.reconcile(alien, run));
        assertEquals(0, cancels.get());
    }

    @Test
    void archiveRetryNeverResubmitsGenerationOrPollsCompletedTask() throws Exception {
        archiveBroken.set(true);
        state = "SUCCEEDED";
        String run = start(input());
        var result = done(run);
        assertEquals("succeeded", result.path("status").asText());
        assertEquals("IMAGE_ARCHIVE_FAILED", result.path("error").asText());
        assertEquals("job_1", result.at("/result/async/jobId").asText());
        int checked = polls.get();
        archiveBroken.set(false);
        assertEquals(
                "ready",
                assets.generated
                        .retry(f.actor, result.at("/artifacts/0/id").asText())
                        .path("status")
                        .asText());
        assertEquals(1, submissions.get());
        assertEquals(1, downloads.get());
        assertEquals(checked, polls.get());
    }

    @Test
    void rejectedSubmissionAndConfirmedTaskFailureAreDifferentKnownFailures() throws Exception {
        submitMode = "reject";
        assertEquals("failed", done(start(input())).path("status").asText());
        assertEquals(0, polls.get());
        submitMode = "ok";
        state = "FAILED";
        assertEquals("failed", done(start(input())).path("status").asText());
        assertEquals(2, submissions.get());
        assertEquals(0, downloads.get());
    }

    @Test
    void oldEpochPollCannotPublishItsLateSuccess() throws Exception {
        state = "SUCCEEDED";
        pollHold = new CountDownLatch(1);
        String run = start(input());
        await(() -> polls.get() == 1);
        f.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_model_run_view SET owner_epoch='other-epoch' WHERE id=?",
                            run);
                    return null;
                });
        pollHold.countDown();
        Thread.sleep(100);
        assertEquals(0, downloads.get());
        assertTrue(assets.list(f.actor, session, null).isEmpty());
        assertNotEquals("succeeded", f.models.get(f.actor, run).path("status").asText());
    }

    @Test
    void idleAndCompletedRunsHaveNoBackgroundSqlOrProviderPolling() throws Exception {
        var sqlCalls = new AtomicInteger();
        var source =
                (javax.sql.DataSource)
                        java.lang.reflect.Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {javax.sql.DataSource.class},
                                (proxy, method, args) -> {
                                    try {
                                        var value = method.invoke(f.db.source, args);
                                        if (!(value instanceof java.sql.Connection connection))
                                            return value;
                                        return java.lang.reflect.Proxy.newProxyInstance(
                                                getClass().getClassLoader(),
                                                new Class<?>[] {java.sql.Connection.class},
                                                (cp, cm, ca) -> {
                                                    if (cm.getName().equals("prepareStatement"))
                                                        sqlCalls.incrementAndGet();
                                                    try {
                                                        return cm.invoke(connection, ca);
                                                    } catch (
                                                            java.lang.reflect
                                                                            .InvocationTargetException
                                                                    error) {
                                                        throw error.getCause();
                                                    }
                                                });
                                    } catch (java.lang.reflect.InvocationTargetException error) {
                                        throw error.getCause();
                                    }
                                });
        f.models.close();
        f.models =
                new ModelConversations(
                        new Resources(new Jdbc(source, f.db.schema), new byte[32], Set.of(f.base)),
                        25,
                        10000);
        f.models.setModelAssets(assets);
        Thread.sleep(150);
        assertEquals(0, sqlCalls.get());
        assertEquals(0, polls.get());
        state = "SUCCEEDED";
        assertEquals("succeeded", done(start(input())).path("status").asText());
        await(() -> f.models.asyncRuns.tasks.isEmpty());
        int completedSql = sqlCalls.get(), completedPolls = polls.get();
        Thread.sleep(150);
        assertEquals(completedSql, sqlCalls.get());
        assertEquals(completedPolls, polls.get());
    }

    @Test
    void actualOpenAiVideoTaskArchivesAuthenticatedContentAndCancelsNoOtherTask() throws Exception {
        byte[] mp4;
        try (var stream = getClass().getResourceAsStream("/media/video.mp4")) {
            assertNotNull(stream);
            mp4 = stream.readAllBytes();
        }
        var contentAuth = new java.util.concurrent.atomic.AtomicReference<String>();
        f.provider.createContext(
                "/v1/videos",
                x -> {
                    try {
                        if (x.getRequestMethod().equals("POST")) {
                            submissions.incrementAndGet();
                            assertTrue(
                                    new String(
                                                    x.getRequestBody().readAllBytes(),
                                                    StandardCharsets.ISO_8859_1)
                                            .contains("name=\"model\""));
                            send(x, 200, "{\"id\":\"video_1\",\"status\":\"queued\"}");
                        } else if (x.getRequestURI().getPath().endsWith("/content")) {
                            downloads.incrementAndGet();
                            contentAuth.set(x.getRequestHeaders().getFirst("Authorization"));
                            x.getResponseHeaders().set("Content-Type", "video/mp4");
                            x.sendResponseHeaders(200, mp4.length);
                            x.getResponseBody().write(mp4);
                            x.close();
                        } else {
                            polls.incrementAndGet();
                            send(
                                    x,
                                    200,
                                    "{\"id\":\"video_1\",\"status\":\"completed\",\"seconds\":\"1.5\"}");
                        }
                    } catch (Exception error) {
                        x.close();
                    }
                });
        var config =
                (ObjectNode)
                        f.resources
                                .get(f.actor, "deployment", f.deployment)
                                .path("config")
                                .deepCopy();
        ((ObjectNode) config.path("endpointConfig"))
                .putObject("video")
                .put("adapter", "openai")
                .put("addressMode", "inherit")
                .put("timeoutMs", 1000);
        f.resources.deployment(f.actor, f.deployment, config);
        var body = input().put("operation", "video");
        ((ObjectNode) body.at("/variants/0")).remove("parameters");
        var result = done(start(body));
        assertEquals("succeeded", result.path("status").asText(), result.toString());
        assertEquals("video/mp4", result.at("/artifacts/0/mime").asText());
        assertEquals("1.5", result.at("/usage/videoSeconds").asText());
        assertEquals("Bearer controlled-test-secret", contentAuth.get());
        assertArrayEquals(mp4, assets.open(f.actor, result.at("/artifacts/0/id").asText()).bytes());
        assertEquals(1, submissions.get());
        assertEquals(1, downloads.get());
        assertFalse(result.toString().contains("controlled-test-secret"));
    }

    @Test
    void actualHttpRunTerminalSseReconnectAndReconcileConflict() throws Exception {
        state = "SUCCEEDED";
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
        api.artifacts = new ArtifactApi(assets);
        try (var models = new ModelApi(f.resources, f.accounts);
                var server =
                        new PlatformServer(
                                0,
                                new ConfigurationStore(f.db.source),
                                Map.of(),
                                null,
                                api.build(models))) {
            models.models.setModelAssets(assets);
            server.start();
            String base = "http://127.0.0.1:" + server.port();
            var client = java.net.http.HttpClient.newHttpClient();
            var post =
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/api/runs"))
                            .timeout(java.time.Duration.ofSeconds(20))
                            .header("Cookie", "studio_session=" + token)
                            .header("Origin", "http://127.0.0.1:5173")
                            .header("X-Studio-Request", "1")
                            .header("Content-Type", "application/json")
                            .POST(
                                    java.net.http.HttpRequest.BodyPublishers.ofString(
                                            input().toString()))
                            .build();
            var submitted = client.send(post, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(202, submitted.statusCode(), submitted.body());
            String run =
                    ConfigurationStore.JSON.readTree(submitted.body()).get(0).path("id").asText();
            var events =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(
                                                    base + "/api/runs/" + run + "/events"))
                                    .timeout(java.time.Duration.ofSeconds(20))
                                    .header("Cookie", "studio_session=" + token)
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, events.statusCode());
            assertTrue(events.body().contains("succeeded"), events.body());
            assertTrue(events.body().contains("submitted"));
            var values = models.models.events(f.actor, run, 0);
            long last = values.get(values.size() - 1).path("id").asLong();
            var reconnect =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(
                                                    base + "/api/runs/" + run + "/events"))
                                    .header("Cookie", "studio_session=" + token)
                                    .header("Last-Event-ID", Long.toString(last))
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, reconnect.statusCode());
            assertFalse(reconnect.body().contains("data:"));
            var conflict =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(
                                                    base + "/api/runs/" + run + "/reconcile"))
                                    .header("Cookie", "studio_session=" + token)
                                    .header("Origin", "http://127.0.0.1:5173")
                                    .header("X-Studio-Request", "1")
                                    .header("Content-Type", "application/json")
                                    .POST(
                                            java.net.http.HttpRequest.BodyPublishers.ofString(
                                                    "{\"providerJobId\":\"unrelated\"}"))
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(409, conflict.statusCode());
            assertEquals(1, submissions.get());
        }
    }
}
