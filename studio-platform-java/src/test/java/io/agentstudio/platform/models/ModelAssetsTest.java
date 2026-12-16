package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;

import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import javax.imageio.ImageIO;

class ModelAssetsTest {
    ModelConversationsTest fixture;
    ModelAssets assets;
    String session;
    Map<String, byte[]> objects = new ConcurrentHashMap<>();
    boolean failRead;

    @BeforeEach
    void setup() throws Exception {
        fixture = new ModelConversationsTest();
        fixture.setup();
        assets =
                new ModelAssets(
                        fixture.resources,
                        new ModelAssets.Blobs() {
                            public void put(String key, byte[] value, String mime) {
                                objects.put(key, value.clone());
                            }

                            public byte[] get(String key) {
                                if (failRead)
                                    throw new IllegalStateException("controlled read failure");
                                return objects.get(key);
                            }
                        },
                        4 * 1024 * 1024,
                        8 * 1024 * 1024);
        fixture.models.setModelAssets(assets);
        session =
                node(fixture.models.assetSession(
                                fixture.actor, node(Map.of("kind", "conversation"))))
                        .path("id")
                        .asText();
    }

    @AfterEach
    void stop() {
        if (fixture != null) fixture.stop();
    }

    static byte[] png() throws Exception {
        var image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB);
        image.setRGB(1, 1, 0xff336699);
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    JsonNode upload() throws Exception {
        return assets.put(fixture.actor, session, null, "测试.png", "image/png", png());
    }

    @Test
    void imageBytesArchiveWithPrivateScopeAndActualSessionList() throws Exception {
        var saved = upload();
        assertEquals("ready", saved.path("status").asText());
        assertFalse(saved.has("objectKey"));
        assertEquals(1, assets.list(fixture.actor, session, null).size());
        assertArrayEquals(png(), assets.open(fixture.actor, saved.path("id").asText()).bytes());
        assertEquals(1, ((List<?>) fixture.models.assets(fixture.actor, session)).size());
        assertTrue(
                objects.keySet()
                        .iterator()
                        .next()
                        .contains(fixture.actor.userId() + "/" + session));
        var other =
                new Accounts.Actor(
                        UUID.randomUUID().toString(),
                        fixture.actor.spaceId(),
                        fixture.actor.tenantId(),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Other",
                        "19900009999",
                        "Test");
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> assets.open(other, saved.path("id").asText()));
    }

    @Test
    void mimeMagicMismatchInvalidImageAndQuotaAreNotSilentlyAccepted() throws Exception {
        assertEquals(
                400,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        assets.put(
                                                fixture.actor,
                                                session,
                                                null,
                                                "false.jpg",
                                                "image/jpeg",
                                                png()))
                        .status);
        assertEquals(
                415,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        assets.put(
                                                fixture.actor,
                                                session,
                                                null,
                                                "script.png",
                                                "image/png",
                                                "<script>bad</script>".getBytes()))
                        .status);
        assertEquals(
                400,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        assets.put(
                                                fixture.actor,
                                                session,
                                                null,
                                                "../bad.png",
                                                "image/png",
                                                png()))
                        .status);
        assertTrue(assets.list(fixture.actor, session, null).isEmpty());
    }

    @Test
    void explicitReconcileAfterReadbackFailureDoesNotUploadAgain() throws Exception {
        failRead = true;
        assertEquals(503, assertThrows(ConfigurationStore.Failure.class, this::upload).status);
        var failed = assets.list(fixture.actor, session, null).get(0);
        assertEquals("upload_failed", failed.path("status").asText());
        assertEquals(1, objects.size());
        failRead = false;
        assertEquals(
                "ready",
                assets.reconcile(fixture.actor, failed.path("id").asText())
                        .path("status")
                        .asText());
        assertEquals(1, objects.size());
    }

    @Test
    void thumbnailHasRealImageBytesAndSoftDeletePreservesPinnedHistoricalBytes() throws Exception {
        var saved = upload();
        String id = saved.path("id").asText();
        var pins = fixture.db.read(c -> assets.pin(c, fixture.actor, node(List.of(id)), session));
        var thumb = assets.thumbnail(fixture.actor, id);
        assertEquals("thumbnails", thumb.path("category").asText());
        assertEquals(id, thumb.path("parentAssetId").asText());
        assertNotNull(
                ImageIO.read(
                        new ByteArrayInputStream(
                                assets.open(fixture.actor, thumb.path("id").asText()).bytes())));
        assets.delete(fixture.actor, id);
        assertEquals(
                404,
                assertThrows(ConfigurationStore.Failure.class, () -> assets.open(fixture.actor, id))
                        .status);
        var snap = ModelConversations.object();
        snap.putObject("endpoint").put("adapter", "openai");
        snap.putObject("capabilities").put("vision", true);
        snap.putArray("messages")
                .addObject()
                .put("role", "user")
                .put("content", "what")
                .set("assetPins", pins);
        assertTrue(
                assets.hydrate(fixture.actor, snap)
                        .at("/messages/0/content/1/image_url/url")
                        .asText()
                        .startsWith("data:image/png;base64,"));
        assertFalse(objects.isEmpty());
    }

    @Test
    void rangeBoundsAndCorruptObjectAreRejected() throws Exception {
        assertArrayEquals(new long[] {2, 5}, ArtifactApi.range("bytes=2-5", 10));
        assertArrayEquals(new long[] {7, 9}, ArtifactApi.range("bytes=-3", 10));
        assertEquals(
                416,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> ArtifactApi.range("bytes=10-", 10))
                        .status);
        assertEquals(
                416,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> ArtifactApi.range("bytes=0-1,3-4", 10))
                        .status);
        var saved = upload();
        objects.replaceAll((k, v) -> new byte[] {1, 2, 3});
        assertEquals(
                "ASSET_HASH_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> assets.open(fixture.actor, saved.path("id").asText()))
                        .getMessage());
    }

    @Test
    void attachmentScopeAndSessionMismatchFailBeforeProviderExecution() throws Exception {
        var saved = upload();
        String other =
                node(fixture.models.assetSession(
                                fixture.actor, node(Map.of("kind", "conversation"))))
                        .path("id")
                        .asText();
        assertEquals(
                "ATTACHMENT_SESSION_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        fixture.db.read(
                                                c ->
                                                        assets.pin(
                                                                c,
                                                                fixture.actor,
                                                                node(
                                                                        List.of(
                                                                                saved.path("id")
                                                                                        .asText())),
                                                                other)))
                        .getMessage());
        assertEquals(0, fixture.requests.get());
    }
}
