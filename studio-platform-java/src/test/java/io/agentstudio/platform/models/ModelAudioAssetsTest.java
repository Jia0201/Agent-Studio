package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;

import java.util.*;

/** Real PCM audio bytes; isolated H2 and the existing explicit object-store fixture. */
class ModelAudioAssetsTest {
    ModelAssetsTest f;

    @BeforeEach
    void setup() throws Exception {
        f = new ModelAssetsTest();
        f.setup();
    }

    @AfterEach
    void close() {
        if (f != null) f.stop();
    }

    @Test
    void audioArchivesWithPrivateFixedPinsAndNoImageMetadata() throws Exception {
        byte[] bytes = ModelSpeechProviderTest.wav();
        var saved =
                f.assets.put(
                        f.fixture.actor,
                        f.session,
                        null,
                        "recording.wav",
                        "application/octet-stream",
                        bytes);
        assertEquals("audios", saved.path("category").asText());
        assertEquals("audio/wav", saved.path("mime").asText());
        assertFalse(saved.has("width"));
        assertFalse(saved.has("height"));
        assertFalse(saved.has("objectKey"));
        var pins =
                f.fixture.db.read(
                        c ->
                                f.assets.pin(
                                        c,
                                        f.fixture.actor,
                                        node(List.of(saved.path("id").asText())),
                                        f.session));
        f.assets.delete(f.fixture.actor, saved.path("id").asText());
        assertArrayEquals(bytes, f.assets.openPin(f.fixture.actor, pins.get(0)).bytes());
        var foreign =
                new Accounts.Actor(
                        UUID.randomUUID().toString(),
                        f.fixture.actor.spaceId(),
                        f.fixture.actor.tenantId(),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Other",
                        "",
                        "Test");
        assertThrows(
                ConfigurationStore.Failure.class, () -> f.assets.openPin(foreign, pins.get(0)));
    }

    @Test
    void audioCannotEnterImageOnlyActionsOrMasqueradeAsAnImage() throws Exception {
        byte[] bytes = ModelSpeechProviderTest.wav();
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        f.assets.put(
                                f.fixture.actor, f.session, null, "fake.png", "image/png", bytes));
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        f.assets.put(
                                f.fixture.actor,
                                f.session,
                                null,
                                "fake.wav",
                                "audio/wav",
                                ModelAssetsTest.png()));
        var saved =
                f.assets.put(
                        f.fixture.actor, f.session, null, "recording.wav", "audio/x-wav", bytes);
        assertEquals(
                "ASSET_THUMBNAIL_NOT_APPLICABLE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        f.assets.thumbnail(
                                                f.fixture.actor, saved.path("id").asText()))
                        .getMessage());
        var pins =
                f.fixture.db.read(
                        c ->
                                f.assets.pin(
                                        c,
                                        f.fixture.actor,
                                        node(List.of(saved.path("id").asText())),
                                        f.session));
        var snap = ModelConversations.object();
        snap.putObject("endpoint").put("adapter", "openai");
        snap.putObject("capabilities").put("vision", true);
        snap.putArray("messages")
                .addObject()
                .put("role", "user")
                .put("content", "bad input")
                .set("assetPins", pins);
        assertEquals(
                "MODEL_CHAT_IMAGE_REQUIRED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.assets.hydrate(f.fixture.actor, snap))
                        .getMessage());
        assertEquals(0, f.fixture.requests.get());
    }

    @Test
    void readbackFailureIsRecoverableWithoutUploadingAnotherObject() throws Exception {
        f.failRead = true;
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        f.assets.put(
                                f.fixture.actor,
                                f.session,
                                null,
                                "recording.wav",
                                "audio/wav",
                                ModelSpeechProviderTest.wav()));
        var failed = f.assets.list(f.fixture.actor, f.session, null).get(0);
        assertEquals("upload_failed", failed.path("status").asText());
        f.failRead = false;
        assertEquals(
                "ready",
                f.assets
                        .reconcile(f.fixture.actor, failed.path("id").asText())
                        .path("status")
                        .asText());
        assertEquals(1, f.objects.size());
        f.objects.replaceAll((key, value) -> new byte[] {1, 2, 3});
        assertEquals(
                "ASSET_HASH_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> f.assets.open(f.fixture.actor, failed.path("id").asText()))
                        .getMessage());
    }
}
