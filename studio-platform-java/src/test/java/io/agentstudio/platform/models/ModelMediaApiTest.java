package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/** Actual platform HTTP routes and SSE, with bounded local fixture lifetimes. */
class ModelMediaApiTest {
    @TempDir Path dir;
    ModelMediaExecutionTest media;
    PlatformServer server;
    ModelApi modelApi;
    HttpClient client = HttpClient.newHttpClient();
    String base, token;

    @BeforeEach
    void setup() throws Exception {
        media = new ModelMediaExecutionTest();
        media.dir = dir;
        media.setup();
        var f = media.f;
        token = Passwords.token();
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
        api.artifacts = new ArtifactApi(media.assets);
        modelApi = new ModelApi(f.resources, f.accounts);
        modelApi.models.setModelAssets(media.assets);
        api.modelApi = modelApi;
        server =
                new PlatformServer(
                        0, new ConfigurationStore(f.db.source), Map.of(), null, api.build());
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        if (server != null) server.close();
        if (modelApi != null) modelApi.close();
        if (media != null) media.stop();
    }

    HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(10))
                .header("Cookie", "studio_session=" + token);
    }

    HttpResponse<String> post(String path, String body) throws Exception {
        return client.send(
                get(path)
                        .header("Origin", "http://127.0.0.1:5173")
                        .header("X-Studio-Request", "1")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void oldPageRunRoutesReturnArtifactsAndSseTerminatesWithReplayCursor() throws Exception {
        var input = media.input("image", false);
        var submitted = post("/api/runs", input.toString());
        assertEquals(202, submitted.statusCode(), submitted.body());
        var first = ConfigurationStore.JSON.readTree(submitted.body()).get(0);
        String run = first.path("id").asText();
        var events =
                client.send(
                        get("/api/runs/" + run + "/events").GET().build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, events.statusCode());
        assertTrue(events.body().contains("artifact.created"));
        assertTrue(events.body().contains("succeeded"));
        assertFalse(events.body().contains("controlled-test-secret"));
        var latest =
                client.send(
                        get("/api/runs/" + run).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
        var view = ConfigurationStore.JSON.readTree(latest.body());
        assertEquals("succeeded", view.path("status").asText());
        assertEquals(1, view.path("artifacts").size());
        String image = view.at("/artifacts/0/id").asText();
        var bytes =
                client.send(
                        get("/api/artifacts/" + image).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, bytes.statusCode());
        assertArrayEquals(media.png, bytes.body());
        var all = modelApi.models.events(media.f.actor, run, 0);
        long last = all.get(all.size() - 1).path("id").asLong();
        var replay =
                client.send(
                        get("/api/runs/" + run + "/events")
                                .header("Last-Event-ID", Long.toString(last))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, replay.statusCode());
        assertFalse(replay.body().contains("data:"));
        assertEquals(202, post("/api/runs", input.toString()).statusCode());
        assertEquals(1, media.generations.get());
    }

    @Test
    void existingArchiveRetryRouteOnlyArchivesAndPrivateDownloadRejectsAnonymous()
            throws Exception {
        media.broken.set(true);
        var submitted = post("/api/runs", media.input("image", false).toString());
        String run = ConfigurationStore.JSON.readTree(submitted.body()).get(0).path("id").asText();
        client.send(
                get("/api/runs/" + run + "/events").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        var view = modelApi.models.get(media.f.actor, run);
        assertEquals("IMAGE_ARCHIVE_FAILED", view.path("error").asText());
        String image = view.at("/artifacts/0/id").asText();
        media.broken.set(false);
        var retry = post("/api/artifacts/" + image + "/retry", "{}");
        assertEquals(200, retry.statusCode(), retry.body());
        assertEquals(
                "ready", ConfigurationStore.JSON.readTree(retry.body()).path("status").asText());
        assertEquals(1, media.generations.get());
        assertEquals(
                401,
                client.send(
                                HttpRequest.newBuilder(URI.create(base + "/api/artifacts/" + image))
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.ofString())
                        .statusCode());
        assertEquals(
                "ready",
                modelApi.models.get(media.f.actor, run).at("/artifacts/0/status").asText());
    }
}
