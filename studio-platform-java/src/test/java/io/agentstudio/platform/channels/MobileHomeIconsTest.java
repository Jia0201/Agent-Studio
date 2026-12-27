package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.AccountAssets;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ExperienceSessionDirectory;
import io.agentstudio.platform.resources.AgentIconsApi;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;

class MobileHomeIconsTest {
    private final ExperienceConsumersTest app = new ExperienceConsumersTest();
    private final HttpClient client = HttpClient.newHttpClient();
    private final Map<String, byte[]> images = new HashMap<>();
    private String base;

    private final AccountAssets.Blobs blobs =
            new AccountAssets.Blobs() {
                public void put(String key, byte[] value) {
                    fail("Reading an icon must never upload it");
                }

                public byte[] get(String key) {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    return images.get(key);
                }
            };

    private String store(byte[] bytes) throws Exception {
        var a = app.owner;
        String key = "agent-icons/" + a.tenantId() + "/" + a.spaceId() + "/" + a.userId() + "/" + id() + ".png";
        images.put(key, bytes);
        var asset =
                ConfigurationStore.JSON.createObjectNode()
                        .put("objectKey", key)
                        .put("sha256", ContentDigests.sha256(bytes))
                        .put("bytes", bytes.length)
                        .put("contentType", "image/png");
        var saved = app.resources.db.tx(c -> app.resources.save(c, a, "agent-icon", null, asset, null));
        return saved.get("id").asText();
    }

    private void publish(String iconId) throws Exception {
        var f = app.fixture;
        var homes = f.experience.homes;
        var current = homes.get(app.owner, f.home);
        var body = (ObjectNode) current.get("document");
        body.put("iconAssetId", iconId);
        var saved = homes.save(app.owner, f.home, current.get("revision").asLong(), id(), body);
        homes.publish(
                app.owner, f.home, id(),
                node(Map.of("versionId", saved.get("versionId").asText(),
                        "expectedRevision", saved.get("revision").asLong())));
        var revision = app.experiences.owned(app.owner, app.publicId).get("revision").asText();
        app.experiences.publish(
                app.owner, app.publicId,
                node(Map.of("expectedRevision", revision, "accessMode", "public", "embedOrigins", List.of())),
                id());
    }

    private String bindMobile(JsonNode access) throws Exception {
        var f = app.fixture;
        String session = id();
        var body = node(Map.of("homeId", f.home, "applicationId", f.app,
                "sessionId", session, "presentation", access.get("presentation")));
        f.db.tx(c -> f.resources.save(c, f.actor, MobileHomes.BINDING, null, body, null));
        return session;
    }

    private String bindExperience(String token) throws Exception {
        var consumer = app.consumers.authenticate(token, null);
        var directory = new ExperienceSessionDirectory(
                consumer.runtimePrincipal(), app.publicId, consumer.identityKind());
        var first = new ExperienceSessionDirectory.First(
                directory, id(), Passwords.digest(id()), false, consumer.snapshot().publication(),
                app.owner.principal(), null, consumer.expiresAt(), 0);
        String session = "exec_" + id().replace("-", "");
        app.resources.db.tx(c -> {
            first.bind(c, session);
            return null;
        });
        return session;
    }

    private HttpResponse<byte[]> get(String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path));
        if (token != null) request.header("Authorization", token);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private void check(String channel, String bearer, String session, byte[] previous, byte[] current)
            throws Exception {
        String path = channel + "/icon";
        assertEquals(401, get(path, null).statusCode());
        assertEquals(400, get(path + "?assetId=" + id(), bearer).statusCode());
        var response = get(path, bearer);
        assertEquals(200, response.statusCode());
        assertEquals("image/png", response.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertTrue(response.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
        assertArrayEquals(current, response.body());
        String pinned = channel + "/sessions/" + session + "/icon";
        assertEquals(400, get(pinned + "?iconAssetId=" + id(), bearer).statusCode());
        assertArrayEquals(previous, get(pinned, bearer).body());
        assertEquals(404, get(channel + "/sessions/" + id() + "/icon", bearer).statusCode());
    }

    @Test
    void channelsReadOnlyTheCurrentOrBoundIconAndNeverUseTheRuntime() throws Exception {
        app.setup();
        var f = app.fixture;
        var icons = new AgentIconsApi(app.accounts, app.resources, blobs);
        var api = new WorkbenchFixture(app.accounts, app.resources, f.channels.parentOrigins, false);
        api.mobileChannel = new MobileChannelApi(
                app.resources, f.experience, f.channels.parentOrigins, f.channels.audienceOrigins, icons);
        api.experienceChannel = new ExperienceChannelApi(app.consumers, null, icons);
        try (var server = new PlatformServer(
                0, new ConfigurationStore(f.db.source), Map.of(), null, api.build())) {
            server.start();
            base = "http://127.0.0.1:" + server.port() + "/api/mobile/";
            var noImage = app.bearer(f.preview());
            assertEquals(404, get("channel/icon", noImage).statusCode());
            byte[] first = {1, 2}, second = {3, 4};
            publish(store(first));
            var access = f.preview();
            String guest = app.bearer(app.consumers.guest(app.publicId, ExperienceConsumersTest.H5));
            String mobileSession = bindMobile(access);
            String guestSession = bindExperience(guest);
            publish(store(second));
            assertEquals(404, get("channel/icon", noImage).statusCode());
            assertArrayEquals(first, get("channel/icon", app.bearer(access)).body());
            check("channel", app.bearer(f.preview()), mobileSession, first, second);
            check("experience-channel", guest, guestSession, first, second);
            String other = app.bearer(app.consumers.guest(app.publicId, ExperienceConsumersTest.H5));
            assertEquals(404, get("experience-channel/sessions/" + guestSession + "/icon", other).statusCode());
        }
    }
}
