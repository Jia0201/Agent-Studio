package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.AccountAssets;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;

import javax.imageio.ImageIO;

class AgentIconsApiTest {
    Jdbc db;
    Resources resources;
    Accounts accounts;
    Accounts.Actor actor;
    AgentIconsApi api;
    Map<String, byte[]> objects = new HashMap<>();
    boolean corrupt;

    @BeforeEach
    void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    return null;
                });
        accounts = new Accounts(db, true);
        var ids = accounts.bootstrap("19900000819", "Controlled-icon-test", "Icon test");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Icon test",
                        "19900000819",
                        "Test");
        resources = new Resources(db, new byte[32], Set.of());
        api =
                new AgentIconsApi(
                        accounts,
                        resources,
                        new AccountAssets.Blobs() {
                            public void put(String k, byte[] b) {
                                objects.put(k, b.clone());
                            }

                            public byte[] get(String k) {
                                return corrupt ? new byte[] {1} : objects.get(k);
                            }
                        });
    }

    static byte[] png(int color) throws Exception {
        var image = new BufferedImage(12, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 12; x++) image.setRGB(x, y, color);
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    @Test
    void normalizesPrivateAssetsWithoutReplacingHistoricalIcon() throws Exception {
        var first = api.upload(actor, png(0xff123456));
        String id = first.path("assetId").asText();
        assertEquals("upload", first.path("kind").asText());
        assertEquals(2, first.size());
        var bytes = api.read(actor, id);
        var clean = ImageIO.read(new ByteArrayInputStream(bytes));
        assertEquals(256, clean.getWidth());
        assertEquals(256, clean.getHeight());
        var second = api.upload(actor, png(0xff987654));
        assertNotEquals(id, second.path("assetId").asText());
        assertArrayEquals(bytes, api.read(actor, id));
        assertEquals(2, resources.list(actor, "agent-icon").size());
        assertTrue(
                objects.keySet().stream()
                        .allMatch(
                                k ->
                                        k.startsWith(
                                                "agent-icons/"
                                                        + actor.tenantId()
                                                        + "/"
                                                        + actor.spaceId()
                                                        + "/"
                                                        + actor.userId()
                                                        + "/")));
        AgentIconsApi.validate(resources, actor, first);
    }

    @Test
    void rejectsForeignUserSpaceTenantAndRevokedMembership() throws Exception {
        var icon = api.upload(actor, png(0xff010203));
        String id = icon.path("assetId").asText();
        for (var other :
                List.of(
                        new Accounts.Actor(
                                UUID.randomUUID().toString(),
                                actor.spaceId(),
                                actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "X",
                                "19900000999",
                                "Test"),
                        new Accounts.Actor(
                                actor.userId(),
                                UUID.randomUUID().toString(),
                                actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "X",
                                "19900000999",
                                "Test"),
                        new Accounts.Actor(
                                actor.userId(),
                                actor.spaceId(),
                                UUID.randomUUID().toString(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "X",
                                "19900000999",
                                "Test"))) {
            assertThrows(ConfigurationStore.Failure.class, () -> api.read(other, id));
            assertThrows(
                    ConfigurationStore.Failure.class,
                    () -> AgentIconsApi.validate(resources, other, icon));
        }
        db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE user_id=? AND"
                                    + " space_id=?",
                            actor.userId(),
                            actor.spaceId());
                    return null;
                });
        assertThrows(ConfigurationStore.Failure.class, () -> api.read(actor, id));
    }

    @Test
    void rejectsInvalidImagesAndStorageMismatchWithoutPersistingAsset() throws Exception {
        assertThrows(
                ConfigurationStore.Failure.class, () -> api.upload(actor, "<svg/>".getBytes()));
        assertEquals(0, objects.size());
        assertEquals(
                413,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.upload(actor, new byte[5 * 1024 * 1024 + 1]))
                        .status);
        corrupt = true;
        assertEquals(
                409,
                assertThrows(ConfigurationStore.Failure.class, () -> api.upload(actor, png(1)))
                        .status);
        assertTrue(resources.list(actor, "agent-icon").isEmpty());
        corrupt = false;
        var icon = api.upload(actor, png(1));
        corrupt = true;
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.read(actor, icon.path("assetId").asText()))
                        .status);
    }

    @Test
    void rejectsUnknownOrMalformedReferencesAndBuiltinNames() throws Exception {
        AgentIconsApi.validate(resources, actor, node(Map.of("kind", "builtin", "name", "bot")));
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        AgentIconsApi.validate(
                                resources,
                                actor,
                                node(Map.of("kind", "builtin", "name", "arbitrary"))));
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        AgentIconsApi.validate(
                                resources,
                                actor,
                                node(
                                        Map.of(
                                                "kind",
                                                "upload",
                                                "assetId",
                                                UUID.randomUUID().toString()))));
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        AgentIconsApi.validate(
                                resources,
                                actor,
                                node(Map.of("kind", "upload", "assetId", "../secret"))));
    }
}
