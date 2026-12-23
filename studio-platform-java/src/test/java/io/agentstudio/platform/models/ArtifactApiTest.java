package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;

import java.io.ByteArrayOutputStream;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

class ArtifactApiTest {
    ModelAssetsTest images;
    PlatformServer server;
    HttpClient client;
    String base, token;

    @BeforeEach
    void setup() throws Exception {
        images = new ModelAssetsTest();
        images.setup();
        startApi(images);
    }

    void startApi(ModelAssetsTest files) throws Exception {
        images = files;
        var f = images.fixture;
        token = Passwords.token();
        String hash = Passwords.digest(token);
        f.db.tx(
                c -> {
                    long now = System.currentTimeMillis();
                    update(
                            c,
                            "INSERT INTO studio_auth_session_view"
                                    + " (token_hash,user_id,space_id,expires_at,last_seen,revoked)"
                                    + " VALUES (?,?,?,?,?,FALSE)",
                            hash,
                            f.actor.userId(),
                            f.actor.spaceId(),
                            now + 86400000,
                            now);
                    return null;
                });
        var api =
                new WorkbenchFixture(
                        f.accounts, f.resources, Set.of("http://127.0.0.1:5173"), false);
        api.artifacts = new ArtifactApi(images.assets);
        api.modelApi = new ModelApi(f.resources, f.accounts);
        api.modelApi.models.setModelAssets(images.assets);
        server =
                new PlatformServer(
                        0, new ConfigurationStore(f.db.source), Map.of(), null, api.build());
        server.start();
        base = "http://127.0.0.1:" + server.port();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        if (server != null) server.close();
        if (images != null) images.stop();
    }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path))
                .header("Cookie", "studio_session=" + token);
    }

    HttpRequest.Builder mutation(String path) {
        return request(path)
                .header("Origin", "http://127.0.0.1:5173")
                .header("X-Studio-Request", "1");
    }

    @Test
    void actualAudioUploadRangeAndAuthenticationUseSamePrivateApi() throws Exception {
        byte[] audio = ModelSpeechProviderTest.wav();
        String boundary = "audio-boundary";
        var body = new ByteArrayOutputStream();
        body.write(
                ("--"
                                + boundary
                                + "\r\n"
                                + "Content-Disposition: form-data; name=\"file\";"
                                + " filename=\"speech.wav\"\r\n"
                                + "Content-Type: audio/wav\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
        body.write(audio);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var uploaded =
                client.send(
                        mutation("/api/artifacts?sessionId=" + images.session)
                                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(201, uploaded.statusCode(), uploaded.body());
        var asset = ConfigurationStore.JSON.readTree(uploaded.body());
        assertEquals("audios", asset.path("category").asText());
        String id = asset.path("id").asText();
        var ranged =
                client.send(
                        request("/api/artifacts/" + id).header("Range", "bytes=0-43").GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, ranged.statusCode());
        assertEquals("audio/wav", ranged.headers().firstValue("Content-Type").orElse(""));
        assertArrayEquals(Arrays.copyOf(audio, 44), ranged.body());
        assertEquals(
                401,
                client.send(
                                HttpRequest.newBuilder(URI.create(base + "/api/artifacts/" + id))
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.ofString())
                        .statusCode());
        var thumbnail =
                client.send(
                        mutation("/api/artifacts/" + id + "/thumbnail")
                                .POST(HttpRequest.BodyPublishers.noBody())
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(400, thumbnail.statusCode());
        assertTrue(thumbnail.body().contains("ASSET_THUMBNAIL_NOT_APPLICABLE"));
    }

    JsonNode uploadImage(byte[] png) throws Exception {
        String boundary = "controlled-boundary";
        var body = new ByteArrayOutputStream();
        body.write(
                ("--"
                                + boundary
                                + "\r\n"
                                + "Content-Disposition: form-data; name=\"file\";"
                                + " filename=\"test.png\"\r\n"
                                + "Content-Type: image/png\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
        body.write(png);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var uploaded =
                client.send(
                        mutation("/api/artifacts?sessionId=" + images.session)
                                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(201, uploaded.statusCode(), uploaded.body());
        assertFalse(uploaded.body().contains("objectKey"));
        return ConfigurationStore.JSON.readTree(uploaded.body());
    }

    @Test
    void multipartUploadAuthenticatedRangeThumbnailListAndSoftDeleteUseActualRoutes()
            throws Exception {
        var asset = uploadImage(ModelAssetsTest.png());
        String id = asset.path("id").asText();
        var listed =
                client.send(
                        request("/api/asset-sessions/" + images.session + "/assets").GET().build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, listed.statusCode());
        assertEquals(
                id, ConfigurationStore.JSON.readTree(listed.body()).get(0).path("id").asText());
        var unauth =
                client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/artifacts/" + id))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(401, unauth.statusCode());
        var ranged =
                client.send(
                        request("/api/artifacts/" + id).header("Range", "bytes=0-7").GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, ranged.statusCode());
        assertArrayEquals(Arrays.copyOf(ModelAssetsTest.png(), 8), ranged.body());
        assertTrue(
                ranged.headers().firstValue("Content-Range").orElse("").startsWith("bytes 0-7/"));
        var thumb =
                client.send(
                        mutation("/api/artifacts/" + id + "/thumbnail")
                                .POST(HttpRequest.BodyPublishers.noBody())
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, thumb.statusCode(), thumb.body());
        assertEquals(
                id, ConfigurationStore.JSON.readTree(thumb.body()).path("parentAssetId").asText());
        var delete =
                client.send(
                        mutation("/api/artifacts/" + id).DELETE().build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, delete.statusCode());
        assertEquals(
                404,
                client.send(
                                request("/api/artifacts/" + id).GET().build(),
                                HttpResponse.BodyHandlers.ofString())
                        .statusCode());
        assertFalse(images.objects.isEmpty());
    }
}
