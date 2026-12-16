package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

/** Faults exercise receipt/spool ordering without generating another provider request. */
class ModelGeneratedSpoolTest {
    @TempDir Path directory;
    ModelConversationsTest f;
    ModelAssets assets;
    String session, run, attempt;
    JsonNode snapshot;

    @BeforeEach
    void setup() throws Exception {
        f = new ModelConversationsTest();
        f.setup();
        assets = new ModelAssets(f.resources, null, 1024, 1024, directory);
        f.models.setModelAssets(assets);
        session =
                node(f.models.assetSession(f.actor, node(Map.of("kind", "experiment"))))
                        .path("id")
                        .asText();
        run = id();
        attempt = id();
        snapshot = node(Map.of("operation", "tts", "assetSessionId", session, "baseUrl", f.base));
        f.db.tx(
                c -> {
                    long now = System.currentTimeMillis();
                    update(
                            c,
                            "INSERT INTO studio_model_run_view"
                                + " (id,tenant_id,space_id,user_id,turn_id,side,status,attempt_id,snapshot_json,output_text,owner_epoch,created_at)"
                                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                            run,
                            f.actor.tenantId(),
                            f.actor.spaceId(),
                            f.actor.userId(),
                            id(),
                            "A",
                            "submitting",
                            attempt,
                            document(c, json(snapshot)),
                            "",
                            f.models.epoch,
                            now);
                    ModelAttempts.start(c, f.actor, run, attempt, now, snapshot);
                    return null;
                });
    }

    @AfterEach
    void close() {
        if (f != null) f.stop();
    }

    ModelSpeechProvider.Result speech() throws Exception {
        return new ModelSpeechProvider.Result(
                ModelSpeechProviderTest.wav(),
                "audio/wav",
                "speech.wav",
                null,
                null,
                ModelConversations.object().put("mime", "audio/wav"));
    }

    long files() throws Exception {
        try (var paths = Files.list(directory)) {
            return paths.count();
        }
    }

    @Test
    void staleAttemptAndCancellationCleanOnlyTheirUnpublishedSpool() throws Exception {
        assertNull(assets.generated.stageSpeech(f.models, f.actor, run, id(), snapshot, speech()));
        assertEquals(0, files());
        f.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_model_run_view SET status='cancelled' WHERE id=?",
                            run);
                    return null;
                });
        assertNull(
                assets.generated.stageSpeech(f.models, f.actor, run, attempt, snapshot, speech()));
        assertEquals(0, files());
        assertEquals(0, f.requests.get());
    }

    @Test
    void quotaRejectionAndInvalidLaterSourceLeaveNoOrphanFiles() throws Exception {
        f.db.tx(
                c -> {
                    f.resources.save(
                            c,
                            f.actor,
                            ModelAssets.KIND,
                            null,
                            node(Map.of("sessionId", session, "size", 1024, "status", "ready")),
                            null);
                    return null;
                });
        assertEquals(
                "ASSET_QUOTA_EXCEEDED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        assets.generated.stageSpeech(
                                                f.models, f.actor, run, attempt, snapshot,
                                                speech()))
                        .getMessage());
        assertEquals(0, files());
        var result =
                new ModelMediaProvider.Result(
                        List.of(
                                new ModelMediaProvider.ImageSource(
                                        "base64",
                                        Base64.getEncoder().encodeToString(ModelAssetsTest.png())),
                                new ModelMediaProvider.ImageSource("base64", "invalid")),
                        null,
                        ModelConversations.object());
        assertThrows(
                Exception.class,
                () -> assets.generated.stage(f.models, f.actor, run, attempt, snapshot, result));
        assertEquals(0, files());
        assertEquals(0, f.requests.get());
    }

    @Test
    void commitAcknowledgementLossPreservesRecoverableSpoolAndCommittedReceipt() throws Exception {
        var armed = new AtomicBoolean(true);
        DataSource fault =
                (DataSource)
                        Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class[] {DataSource.class},
                                (proxy, method, args) -> {
                                    try {
                                        Object value = method.invoke(f.db.source, args);
                                        if (!method.getName().equals("getConnection")) return value;
                                        Connection connection = (Connection) value;
                                        return Proxy.newProxyInstance(
                                                getClass().getClassLoader(),
                                                new Class[] {Connection.class},
                                                (p, m, a) -> {
                                                    try {
                                                        Object result = m.invoke(connection, a);
                                                        if (m.getName().equals("commit")
                                                                && armed.compareAndSet(true, false))
                                                            throw new SQLException(
                                                                    "controlled lost commit"
                                                                            + " acknowledgement");
                                                        return result;
                                                    } catch (InvocationTargetException e) {
                                                        throw e.getCause();
                                                    }
                                                });
                                    } catch (InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });
        var resources =
                new Resources(
                        new Jdbc(fault, f.db.schema), new byte[32], f.resources.testEndpoints);
        var interrupted = new ModelAssets(resources, null, 1024, 1024, directory);
        assertThrows(
                SQLException.class,
                () ->
                        interrupted.generated.stageSpeech(
                                f.models, f.actor, run, attempt, snapshot, speech()));
        assertEquals(1, files());
        var result = f.models.get(f.actor, run).path("result");
        assertEquals("succeeded", result.path("generationStatus").asText());
        String id = result.at("/artifacts/0/id").asText();
        var record = f.db.read(c -> assets.record(c, f.actor, id, null, false));
        var source = assets.generated.source(f.actor, record);
        assertArrayEquals(
                ModelSpeechProviderTest.wav(), Base64.getDecoder().decode(source.value()));
        assertEquals(0, f.requests.get());
    }
}
