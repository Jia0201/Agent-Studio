package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static io.agentstudio.platform.persistence.Jdbc.number;
import static io.agentstudio.platform.persistence.Jdbc.one;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.models.AssetAnalysisService.AgentImage;
import io.agentstudio.platform.models.AssetAnalysisService.AuthorizedReader;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** The authorized file channel supplies the bytes. The loopback provider sees the actual request. */
class AgentImageAnalysisTest {
    private final String sessionId = id(), runId = id(), fileId = id();
    private ModelAssetsTest files;
    private ModelConversationsTest fixture;
    private AssetAnalysisService service;
    private Accounts.Actor actor;
    private byte[] png;
    private String hash;
    private AgentImage ref;

    @BeforeEach
    void setup() throws Exception {
        files = new ModelAssetsTest();
        files.setup();
        fixture = files.fixture;
        actor = fixture.actor;
        var deployment = (ObjectNode) fixture.resources.get(actor, "deployment", fixture.deployment)
                .path("config").deepCopy();
        ((ObjectNode) deployment.get("capabilities")).put("vision", true);
        fixture.resources.deployment(actor, fixture.deployment, deployment);
        service = new AssetAnalysisService(fixture.models, new PlatformConfiguration(Map.of()));
        png = ModelAssetsTest.png();
        hash = ContentDigests.sha256(png);
        ref = image(runId, png.length, hash);
    }

    @AfterEach
    void close() {
        if (files != null) files.stop();
    }

    private AgentImage image(String run, int size, String digest) {
        return new AgentImage(actor.tenantId(), actor.spaceId(), actor.userId(),
                sessionId, run, fileId, size, digest);
    }

    private ObjectNode options() {
        return JSON.createObjectNode().put("requestId", id()).put("mode", "vision")
                .put("deploymentId", fixture.deployment).put("prompt", "描述图片中的颜色");
    }

    private JsonNode analyze(AgentImage source, AuthorizedReader reader, JsonNode request)
            throws Exception {
        return service.analyzeAuthorized(actor, source, reader, request, () -> false);
    }

    private static void rejected(Executable operation) {
        var failure = assertThrows(Failure.class, operation);
        assertTrue(failure.status >= 400 && failure.status < 500);
    }

    private void noAssetCopy() throws Exception {
        assertTrue(files.objects.isEmpty());
        long count = fixture.db.read(c -> number(one(c,
                "SELECT COUNT(*) AS n FROM studio_res_item_view WHERE kind=?", ModelAssets.KIND), "n"));
        assertEquals(0L, count);
    }

    @Test
    void sendsAuthorizedImageAndPromptOnceThenRechecksAccessOnReplay() throws Exception {
        var requests = new AtomicInteger();
        AuthorizedReader allowed = (owner, expected) -> {
            assertEquals(actor.principal(), owner.principal());
            assertEquals(ref, expected);
            requests.incrementAndGet();
            return png.clone();
        };
        var request = options();
        var result = analyze(ref, allowed, request);
        assertEquals(request.get("requestId"), result.get("requestId"));
        assertEquals("succeeded", result.at("/vision/status").asText());
        assertEquals("hello", result.at("/vision/text").asText());
        assertFalse(result.has("ocr"));
        assertEquals(1, fixture.requests.get());
        var body = fixture.bodies.get(0);
        assertEquals("controlled-chat", body.path("model").asText());
        assertEquals("user", body.at("/messages/0/role").asText());
        var content = body.at("/messages/0/content");
        assertEquals(2, content.size());
        assertEquals("text", content.at("/0/type").asText());
        assertEquals(request.get("prompt"), content.at("/0/text"));
        assertEquals("image_url", content.at("/1/type").asText());
        var encoded = Base64.getEncoder().encodeToString(png);
        assertEquals("data:image/png;base64," + encoded, content.at("/1/image_url/url").asText());
        assertFalse(result.toString().contains(encoded));
        for (String privateId : List.of(sessionId, runId, fileId, actor.userId()))
            assertFalse(body.toString().contains(privateId));

        int beforeReplay = requests.get();
        assertTrue(beforeReplay > 0);
        var replay = analyze(ref, allowed, request.deepCopy());
        assertTrue(requests.get() > beforeReplay);
        assertEquals(result.get("createdAt"), replay.get("createdAt"));
        assertEquals("hello", replay.at("/vision/text").asText());
        var changed = request.deepCopy().put("prompt", "改为描述图片中的形状");
        assertEquals(409, assertThrows(Failure.class, () -> analyze(ref, allowed, changed)).status);
        rejected(() -> analyze(ref, (owner, expected) -> {
            throw fail(403, "FILE_ACCESS_REVOKED");
        }, request));
        assertEquals(1, fixture.requests.get());
        noAssetCopy();
    }

    @Test
    void rejectsForeignIdentityBeforeOpeningAndDelegatesTurnChecksToTheReader() throws Exception {
        AuthorizedReader mustNotOpen = (owner, source) -> {
            throw new AssertionError("Foreign reference reached the file channel");
        };
        for (var foreign : List.of(
                new AgentImage(id(), actor.spaceId(), actor.userId(), sessionId, runId, fileId, png.length, hash),
                new AgentImage(actor.tenantId(), id(), actor.userId(), sessionId, runId, fileId, png.length, hash),
                new AgentImage(actor.tenantId(), actor.spaceId(), id(), sessionId, runId, fileId, png.length, hash))) {
            rejected(() -> analyze(foreign, mustNotOpen, options()));
        }
        var otherTurn = image(id(), png.length, hash);
        var checks = new AtomicInteger();
        rejected(() -> analyze(otherTurn, (owner, source) -> {
            checks.incrementAndGet();
            if (!ref.equals(source)) throw fail(403, "FILE_OUTSIDE_CURRENT_TURN");
            return png.clone();
        }, options()));
        assertEquals(1, checks.get());
        rejected(() -> analyze(ref, mustNotOpen, options().put("url", "invalid")));
        assertEquals(0, fixture.requests.get());
        noAssetCopy();
    }

    @Test
    void rejectsChangedLengthDigestOrNonImageBeforeDispatch() throws Exception {
        AuthorizedReader read = (owner, source) -> png.clone();
        rejected(() -> analyze(image(runId, png.length + 1, hash), read, options()));
        rejected(() -> analyze(image(runId, png.length, "0".repeat(64)), read, options()));
        var wav = ModelSpeechProviderTest.wav();
        var nonImage = image(runId, wav.length, ContentDigests.sha256(wav));
        rejected(() -> analyze(nonImage, (owner, source) -> wav.clone(), options()));
        assertEquals(0, fixture.requests.get());
        noAssetCopy();
    }

    @Test
    void serverSideLocalOcrAndCombinedModeUseOnlyAuthorizedBytes() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("studio.test.ocr.modules") != null);
        service = new AssetAnalysisService(fixture.models, new PlatformConfiguration(Map.of(
                "STUDIO_ASSET_OCR_NODE", System.getProperty("studio.test.ocr.node"),
                "STUDIO_ASSET_OCR_MODULES", System.getProperty("studio.test.ocr.modules"))));
        var original = AssetOcrTest.image(true);
        var input = image(runId, original.length, ContentDigests.sha256(original));
        var local = JSON.createObjectNode().put("mode", "ocr").put("requestId", id());
        var reads = new AtomicInteger();
        AuthorizedReader reader = (owner, expected) -> {
            assertEquals(input, expected);
            reads.incrementAndGet();
            return original.clone();
        };
        assertThrows(java.util.concurrent.CancellationException.class,
                () -> service.analyzeAuthorized(actor, input, reader, local, () -> true));
        assertEquals(0, reads.get());
        var recognized = analyze(input, reader, local);
        assertEquals("中文识别测试STUDIO2026", recognized.at("/ocr/text").asText().replaceAll("\\s+", ""));
        assertFalse(recognized.has("vision"));
        assertEquals(0, fixture.requests.get());
        fixture.behavior = "http-error";
        var both = analyze(input, reader, options().put("mode", "both"));
        assertEquals(3, reads.get());
        assertEquals(recognized.get("ocr"), both.get("ocr"));
        assertEquals("failed", both.at("/vision/status").asText());
        assertEquals(1, fixture.requests.get());
        assertFalse(fixture.bodies.get(0).toString().contains("中文识别测试"));
        noAssetCopy();
    }

    @Test
    void bothChecksTheTurnAgainBeforeSendingAndRefusesChangedDeployment() throws Exception {
        var n = new AtomicInteger();
        var result = analyze(ref, (owner, source) -> {
            if (n.incrementAndGet() == 2) throw fail(403, "FILE_ACCESS_REVOKED");
            return png.clone();
        }, options().put("mode", "both"));
        assertEquals("ASSET_UNAVAILABLE", result.at("/vision/error").asText());
        assertEquals(2, n.get());
        n.set(0);
        result = analyze(ref, (owner, source) -> {
            if (n.incrementAndGet() == 2) {
                ObjectNode config = fixture.resources.get(actor, "deployment", fixture.deployment)
                        .path("config").deepCopy();
                config.put("model", "another-model");
                fixture.resources.deployment(actor, fixture.deployment, config);
            }
            return png.clone();
        }, options().put("mode", "both"));
        assertEquals("MODEL_CHANGED", result.at("/vision/error").asText());
        assertEquals(0, fixture.requests.get());
        noAssetCopy();
    }

    @Test
    void unavailableOcrDoesNotSuppressVisionOrRepeatItOnReplay() throws Exception {
        var request = options().put("mode", "both");
        for (int i = 0; i < 2; i++) {
            var result = analyze(ref, (owner, source) -> png.clone(), request);
            assertEquals("failed", result.at("/ocr/status").asText());
            assertEquals("succeeded", result.at("/vision/status").asText());
            assertEquals("hello", result.at("/vision/text").asText());
        }
        assertEquals(1, fixture.requests.get());
        noAssetCopy();
    }
}
