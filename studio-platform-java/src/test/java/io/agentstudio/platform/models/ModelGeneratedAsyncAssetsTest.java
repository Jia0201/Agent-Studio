package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;

class ModelGeneratedAsyncAssetsTest {
    @TempDir Path dir;
    ModelConversationsTest f;
    ModelAssets assets;
    String session, run, attempt;
    ObjectNode snapshot;
    Path video;
    AtomicInteger downloads = new AtomicInteger(), writes = new AtomicInteger();
    AtomicBoolean broken = new AtomicBoolean();
    String authorization;

    @BeforeEach
    void setup() throws Exception {
        f = new ModelConversationsTest();
        f.setup();
        video = dir.resolve("video.mp4");
        try (var in = getClass().getResourceAsStream("/media/video.mp4")) {
            Files.copy(in, video);
        }
        Files.createDirectories(dir.resolve("objects"));
        var blobs =
                new ModelAssets.Blobs() {
                    public void put(String k, byte[] b, String mime) {
                        throw new AssertionError("byte[] put forbidden");
                    }

                    public byte[] get(String k) {
                        throw new AssertionError("byte[] get forbidden");
                    }

                    Path file(String k) {
                        return dir.resolve("objects").resolve(Passwords.digest(k));
                    }

                    public void putFile(String k, Path input, String mime) throws Exception {
                        writes.incrementAndGet();
                        if (broken.get()) throw new IOException("controlled store failure");
                        Files.copy(input, file(k), StandardCopyOption.REPLACE_EXISTING);
                    }

                    public void getToFile(String k, Path output, long limit) throws Exception {
                        try (var in = Files.newInputStream(file(k))) {
                            ModelMediaFiles.copy(in, output, limit);
                        }
                    }
                };
        assets =
                new ModelAssets(
                        f.resources,
                        blobs,
                        256 * 1024 * 1024,
                        1024L * 1024 * 1024,
                        dir.resolve("spool"));
        f.models.setModelAssets(assets);
        session =
                node(f.models.assetSession(f.actor, node(Map.of("kind", "experiment"))))
                        .path("id")
                        .asText();
        run = id();
        attempt = id();
        var deployment = f.resources.get(f.actor, "deployment", f.deployment);
        snapshot =
                ModelConversations.object()
                        .put("operation", "video")
                        .put("assetSessionId", session)
                        .put("baseUrl", f.base)
                        .put("credentialId", deployment.path("credentialId").asText())
                        .put("credentialVersion", 1)
                        .put("providerId", deployment.path("providerId").asText());
        snapshot.putObject("endpoint").put("adapter", "openai").put("addressMode", "inherit");
        f.db.tx(
                c -> {
                    long now = System.currentTimeMillis();
                    update(
                            c,
                            "INSERT INTO studio_model_run_view"
                                + " (id,tenant_id,space_id,user_id,turn_id,side,status,attempt_id,snapshot_json,output_text,owner_epoch,created_at,result_json)"
                                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                            run,
                            f.actor.tenantId(),
                            f.actor.spaceId(),
                            f.actor.userId(),
                            id(),
                            "A",
                            "running",
                            attempt,
                            document(c, json(snapshot)),
                            "",
                            f.models.epoch,
                            now,
                            document(
                                    c, "{\"async\":{\"jobId\":\"job_1\",\"cancelIntentAt\":123}}"));
                    ModelAttempts.start(c, f.actor, run, attempt, now, snapshot);
                    return null;
                });
        f.provider.createContext(
                "/v1/videos/job_1/content",
                e -> {
                    downloads.incrementAndGet();
                    authorization = e.getRequestHeaders().getFirst("Authorization");
                    try {
                        e.getResponseHeaders().set("Content-Type", "video/mp4");
                        e.sendResponseHeaders(200, Files.size(video));
                        Files.copy(video, e.getResponseBody());
                    } finally {
                        e.close();
                    }
                });
    }

    @AfterEach
    void stop() {
        if (f != null) f.stop();
    }

    ModelAsyncMediaProvider.Status result(String kind, String value) {
        return new ModelAsyncMediaProvider.Status(
                "job_1",
                ModelAsyncMediaProvider.State.SUCCEEDED,
                List.of(new ModelAsyncMediaProvider.Source(kind, value)),
                null,
                4d,
                null,
                ModelConversations.object().put("state", "succeeded"));
    }

    @Test
    void providerContentUsesFrozenCredentialAndArchiveRetryNeverDownloadsTwice() throws Exception {
        broken.set(true);
        var receipt =
                assets.generated.stageAsync(
                        f.models,
                        f.actor,
                        run,
                        attempt,
                        snapshot,
                        result("provider-content", "job_1"),
                        "controlled-test-secret");
        assertEquals(123, receipt.at("/async/cancelIntentAt").asInt());
        String asset = receipt.at("/artifacts/0/id").asText();
        assertFalse(receipt.toString().contains("controlled-test-secret"));
        f.resources.credential(
                f.actor,
                snapshot.path("credentialId").asText(),
                node(Map.of("secret", "controlled-rotated-secret")));
        assertEquals("4.0", f.models.get(f.actor, run).at("/usage/videoSeconds").asText());
        assertThrows(
                ConfigurationStore.Failure.class, () -> assets.generated.retry(f.actor, asset));
        assertEquals("Bearer controlled-test-secret", authorization);
        assertEquals(1, downloads.get());
        broken.set(false);
        assertEquals("ready", assets.generated.retry(f.actor, asset).path("status").asText());
        assertEquals(1, downloads.get());
        try (var opened = assets.openFile(f.actor, asset)) {
            assertEquals(ModelMediaFiles.digest(video), ModelMediaFiles.digest(opened.path()));
        }
        assertEquals(0, f.requests.get());
    }

    @Test
    void externalUrlNeverReceivesAuthorizationAndVersionDriftCannotAlterDownloadedSpool()
            throws Exception {
        var receipt =
                assets.generated.stageAsync(
                        f.models,
                        f.actor,
                        run,
                        attempt,
                        snapshot,
                        result("url", f.base + "/videos/job_1/content"),
                        "controlled-test-secret");
        String asset = receipt.at("/artifacts/0/id").asText();
        assets.generated.retry(f.actor, asset);
        assertNull(authorization);
        assertEquals(1, downloads.get());
        assertEquals("video/mp4", assets.metadata(f.actor, asset).path("mime").asText());
    }

    @Test
    void staleEpochAndDuplicateReceiptDoNotCreateAdditionalAssets() throws Exception {
        var result = result("provider-content", "job_1");
        assertNull(
                assets.generated.stageAsync(
                        f.models, f.actor, run, id(), snapshot, result, "controlled-test-secret"));
        var first =
                assets.generated.stageAsync(
                        f.models,
                        f.actor,
                        run,
                        attempt,
                        snapshot,
                        result,
                        "controlled-test-secret");
        var second =
                assets.generated.stageAsync(
                        f.models,
                        f.actor,
                        run,
                        attempt,
                        snapshot,
                        result,
                        "controlled-test-secret");
        assertEquals(first.toString(), second.toString());
        assertEquals(1, assets.list(f.actor, session, null).size());
        try (var files = Files.list(dir.resolve("spool"))) {
            assertEquals(1, files.count());
        }
        assertEquals(0, downloads.get());
    }

    @Test
    void revokedCredentialBlocksAuthenticatedDownloadButDoesNotGenerateAgain() throws Exception {
        var receipt =
                assets.generated.stageAsync(
                        f.models,
                        f.actor,
                        run,
                        attempt,
                        snapshot,
                        result("provider-content", "job_1"),
                        "controlled-test-secret");
        f.resources.credential(
                f.actor, snapshot.path("credentialId").asText(), node(Map.of("revoke", true)));
        assertEquals(
                "CREDENTIAL_UNAVAILABLE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        assets.generated.retry(
                                                f.actor, receipt.at("/artifacts/0/id").asText()))
                        .getMessage());
        assertEquals(0, downloads.get());
        assertEquals(0, f.requests.get());
    }

    @Test
    void absentFinalUsagePreservesSubmitMetricsAndExplicitZeroOverrides() throws Exception {
        var previous =
                node(
                        Map.of(
                                "inputTokens",
                                "12",
                                "outputTokens",
                                "3",
                                "totalTokens",
                                "15",
                                "videoSeconds",
                                "4",
                                "raw",
                                Map.of(
                                        "input_tokens",
                                        12,
                                        "output_tokens",
                                        3,
                                        "total_tokens",
                                        15)));
        assertEquals(previous, assets.generated.mergeUsage(previous, null));
        var merged = assets.generated.mergeUsage(previous, node(Map.of("input_tokens", 0)));
        assertEquals("0", merged.path("inputTokens").asText());
        assertEquals("15", merged.path("totalTokens").asText());
        assertEquals("4", merged.path("videoSeconds").asText());
        assertEquals(0, merged.at("/raw/input_tokens").asInt());
        assertEquals(3, merged.at("/raw/output_tokens").asInt());
        f.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_model_run_view SET usage_json=? WHERE id=?",
                            document(c, json(previous)),
                            run);
                    return null;
                });
        assets.generated.stageAsync(
                f.models,
                f.actor,
                run,
                attempt,
                snapshot,
                result("provider-content", "job_1"),
                "controlled-test-secret");
        assertEquals("12", f.models.get(f.actor, run).at("/usage/inputTokens").asText());
        assertEquals("15", f.models.get(f.actor, run).at("/usage/totalTokens").asText());
    }
}
