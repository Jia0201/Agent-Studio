package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.*;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

class ModelGenerationFinalizationTest {
    @TempDir Path dir;

    static DataSource failFirstAssetProjection(DataSource source, AtomicInteger failures) {
        var submitter = Thread.currentThread();
        return (DataSource)
                Proxy.newProxyInstance(
                        ModelGenerationFinalizationTest.class.getClassLoader(),
                        new Class<?>[] {DataSource.class},
                        (p, m, a) -> {
                            try {
                                var value = m.invoke(source, a);
                                if (!(value instanceof Connection connection)) return value;
                                return Proxy.newProxyInstance(
                                        ModelGenerationFinalizationTest.class.getClassLoader(),
                                        new Class<?>[] {Connection.class},
                                        (cp, cm, ca) -> {
                                            if (cm.getName().equals("prepareStatement")
                                                    && ca[0].toString().contains("AND r.id IN (")
                                                    && Thread.currentThread() != submitter
                                                    && failures.getAndIncrement() == 0)
                                                throw new SQLException(
                                                        "controlled finalization SELECT failure");
                                            try {
                                                return cm.invoke(connection, ca);
                                            } catch (InvocationTargetException e) {
                                                throw e.getCause();
                                            }
                                        });
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
    }

    @Test
    void imageFinalizationFailureRepairsCommittedReceiptAndKeepsUsage() throws Exception {
        var fixture = new ModelMediaExecutionTest();
        fixture.dir = dir;
        fixture.setup();
        try {
            var f = fixture.f;
            var failures = new AtomicInteger();
            f.models.close();
            f.models =
                    new ModelConversations(
                            new Resources(
                                    new Jdbc(
                                            failFirstAssetProjection(f.db.source, failures),
                                            f.db.schema),
                                    new byte[32],
                                    Set.of(f.base)));
            f.models.setModelAssets(fixture.assets);
            var submitted = f.models.submit(f.actor, fixture.input("image", false)).get(0);
            var done = f.done(submitted.path("id").asText());
            assertEquals("succeeded", done.path("status").asText(), done.toString());
            assertEquals("ready", done.at("/result/assetStatus").asText());
            assertTrue(done.path("error").isNull());
            assertEquals("0", done.at("/usage/inputTokens").asText());
            assertEquals(1, fixture.generations.get());
            assertTrue(failures.get() > 0, "The asynchronous finalization failure must fire");
            assertTrue(
                    f.models.events(f.actor, done.path("id").asText(), 0).stream()
                            .anyMatch(
                                    e ->
                                            e.at("/data/reason")
                                                    .asText()
                                                    .equals("CONFIRMED_GENERATION_FINALIZED")));
        } finally {
            fixture.stop();
        }
    }

    @Test
    void speechFinalizationFailureDoesNotLoseCommittedAudio() throws Exception {
        var fixture = new ModelSpeechExecutionTest();
        fixture.dir = dir;
        fixture.setup();
        try {
            var f = fixture.f;
            var failures = new AtomicInteger();
            f.models.close();
            f.models =
                    new ModelConversations(
                            new Resources(
                                    new Jdbc(
                                            failFirstAssetProjection(f.db.source, failures),
                                            f.db.schema),
                                    new byte[32],
                                    Set.of(f.base)));
            f.models.setModelAssets(fixture.media.assets);
            var submitted = f.models.submit(f.actor, fixture.input("tts", false)).get(0);
            var done = f.done(submitted.path("id").asText());
            assertEquals("succeeded", done.path("status").asText(), done.toString());
            assertEquals("ready", done.at("/result/assetStatus").asText());
            assertEquals("audio/wav", done.at("/artifacts/0/mime").asText());
            assertEquals(1, fixture.requests.get());
            assertFalse(done.path("usage").isNull());
            assertTrue(failures.get() > 0, "The asynchronous finalization failure must fire");
            assertTrue(
                    f.models.events(f.actor, done.path("id").asText(), 0).stream()
                            .anyMatch(
                                    e ->
                                            e.at("/data/reason")
                                                    .asText()
                                                    .equals("CONFIRMED_GENERATION_FINALIZED")));
        } finally {
            fixture.stop();
        }
    }

    @Test
    void startupRepairsOnlyUnknownWithCommittedReceiptWithoutProviderOrArchiveReplay()
            throws Exception {
        var fixture = new ModelMediaExecutionTest();
        fixture.dir = dir;
        fixture.setup();
        try {
            var f = fixture.f;
            fixture.hold = new CountDownLatch(1);
            var queued = f.models.submit(f.actor, fixture.input("image", false)).get(0);
            fixture.awaitSubmitted();
            var result =
                    new ModelMediaProvider.Result(
                            List.of(
                                    new ModelMediaProvider.ImageSource(
                                            "base64",
                                            Base64.getEncoder().encodeToString(fixture.png))),
                            null,
                            ModelConversations.object().put("images", 1));
            fixture.assets.generated.stage(
                    f.models,
                    f.actor,
                    queued.path("id").asText(),
                    queued.path("attemptId").asText(),
                    queued.path("snapshot"),
                    result);
            f.db.tx(
                    c -> {
                        update(
                                c,
                                "UPDATE studio_model_run_view SET"
                                    + " status='submitting_unknown',error_code='IMAGE_RESULT_PERSISTENCE_UNKNOWN'"
                                    + " WHERE id=?",
                                queued.path("id").asText());
                        return null;
                    });
            try (var replacement = new ModelConversations(f.resources)) {
                replacement.recover();
                assertEquals(
                        "succeeded",
                        f.models.get(f.actor, queued.path("id").asText()).path("status").asText());
                assertEquals(
                        "IMAGE_ARCHIVE_FAILED",
                        f.models.get(f.actor, queued.path("id").asText()).path("error").asText());
                assertTrue(fixture.blobs.isEmpty());
                assertEquals(1, fixture.generations.get());
            }
        } finally {
            fixture.stop();
        }
    }
}
