package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.nio.file.Path;
import java.util.*;

public class MobileHomesTest {
    public static String jsonValue(String value, String path) throws Exception {
        if (value == null) return null;
        return ConfigurationStore.JSON.readTree(value).path(path.substring(2)).asText();
    }

    Jdbc db;
    MobileHomes homes;
    Accounts.Actor actor;

    @BeforeEach
    void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    c.createStatement()
                            .execute(
                                    "CREATE ALIAS JSON_VALUE FOR"
                                        + " 'io.agentstudio.platform.channels.MobileHomesTest.jsonValue'");
                    return null;
                });
        var accounts = new Accounts(db, true);
        var ids = accounts.bootstrap("19900000505", "Controlled-home-only", "首页测试");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "测试",
                        "19900000505",
                        "测试空间");
        homes = new MobileHomes(new Resources(db, new byte[32], Set.of()));
    }

    ObjectNode doc(String name) {
        var b =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("kind", "mobile_home")
                        .put("name", name)
                        .putNull("applicationId")
                        .put("style", "chatgpt")
                        .put("title", "标题")
                        .put("description", "")
                        .put("inputPlaceholder", "输入消息")
                        .put("showHistory", true)
                        .put("showAttachments", false)
                        .put("showVoice", false);
        b.putArray("questions");
        b.putArray("cardVersionIds");
        return b;
    }

    @Test
    void homeIconsRequireAnOwnedResourceAndRejectExternalImages() throws Exception {
        var cases =
                ConfigurationStore.JSON.readTree(
                        Path.of("../studio-contracts/fixtures/mobile-home-icons.json").toFile());
        var absent = doc("图标").setAll((ObjectNode) cases.at("/valid/1"));
        var missing =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () -> homes.save(actor, null, null, "missing", absent));
        assertEquals(404, missing.status);
        assertEquals("RESOURCE_NOT_FOUND", missing.getMessage());
        for (var example : cases.path("invalid")) {
            var input = doc("图标").setAll((ObjectNode) example);
            var failure =
                    assertThrows(
                            ConfigurationStore.Failure.class,
                            () -> homes.save(actor, null, null, id(), input));
            assertEquals(400, failure.status);
            assertEquals("INVALID_MOBILE_HOME", failure.getMessage());
        }
        assertTrue(node(homes.list(actor)).path("items").isEmpty());
    }

    @Test
    void initializesRealPrivateTemplatesOnce() throws Exception {
        homes.initialize(actor);
        homes.initialize(actor);
        var items = node(homes.list(actor)).path("items");
        assertEquals(5, items.size());
        for (var home : items) {
            assertTrue(home.hasNonNull("publishedVersionId"));
            assertEquals(1, home.at("/document/inputsVersion").asInt());
            assertTrue(home.at("/document/showAttachments").asBoolean());
            assertTrue(home.at("/document/showVoice").isBoolean());
            assertFalse(home.at("/document/showVoice").asBoolean());
            assertEquals(
                    home.path("versionId"),
                    homes.presentation(actor, home.path("id").asText()).path("versionId"));
        }
        assertEquals(
                10L,
                db.<Long>read(
                                c ->
                                        number(
                                                one(
                                                        c,
                                                        "SELECT COUNT(*) AS n FROM"
                                                            + " studio_res_item_view"),
                                                "n"))
                        .longValue());
    }

    @Test
    void savedDraftDoesNotChangePublishedVersionAndRollbackDoesNotChangeDraft() throws Exception {
        var first = homes.save(actor, null, null, "create", doc("第一版"));
        String id = first.path("id").asText();
        assertTrue(first.path("publishedVersionId").isNull());
        assertEquals(
                409,
                assertThrows(ConfigurationStore.Failure.class, () -> homes.presentation(actor, id))
                        .status);
        homes.publish(
                actor,
                id,
                "publish",
                node(Map.of("versionId", first.path("versionId").asText(), "expectedRevision", 1)));
        var fixed = homes.presentation(actor, id);
        var second = homes.save(actor, id, 1L, "edit", doc("第二版"));
        assertEquals("第一版", homes.presentation(actor, id).at("/document/name").asText());
        homes.publish(
                actor,
                id,
                "publish-2",
                node(
                        Map.of(
                                "versionId",
                                second.path("versionId").asText(),
                                "expectedRevision",
                                2)));
        homes.publish(
                actor,
                id,
                "rollback",
                node(Map.of("versionId", first.path("versionId").asText(), "expectedRevision", 2)));
        assertEquals(fixed, homes.presentation(actor, id));
        assertEquals("第二版", homes.get(actor, id).at("/document/name").asText());
        assertEquals(2, node(homes.versions(actor, id)).path("items").size());
    }

    @Test
    void controlsRoundTripThroughDraftAndPublicationAndInvalidUpdatesDoNotWrite() throws Exception {
        var cases =
                ConfigurationStore.JSON.readTree(
                        Path.of("../studio-contracts/fixtures/mobile-home-controls.json").toFile());
        var body = doc("入口开关");
        body.remove(List.of("showAttachments", "showVoice"));
        String id = null;
        long revision = 0;
        for (var example : cases.path("valid")) {
            var input = body.deepCopy().setAll((ObjectNode) example);
            var saved =
                    homes.save(actor, id, id == null ? null : revision, "save-" + revision, input);
            id = saved.path("id").asText();
            revision++;
            assertEquals(revision, saved.path("revision").asLong());
            assertEquals(input, homes.get(actor, id).path("document"));
            homes.publish(
                    actor,
                    id,
                    "publish-" + revision,
                    node(
                            Map.of(
                                    "versionId", saved.path("versionId").asText(),
                                    "expectedRevision", revision)));
            assertEquals(input, homes.presentation(actor, id).path("document"));
        }
        var homeId = id;
        var expectedRevision = revision;
        var before = homes.get(actor, homeId);
        for (var example : cases.path("invalid")) {
            var input = body.deepCopy().setAll((ObjectNode) example);
            var key = UUID.randomUUID().toString();
            var error =
                    assertThrows(
                            ConfigurationStore.Failure.class,
                            () -> homes.save(actor, homeId, expectedRevision, key, input));
            assertEquals(400, error.status);
            assertEquals("INVALID_MOBILE_HOME", error.getMessage());
        }
        assertEquals(before, homes.get(actor, homeId));
    }

    @Test
    void conflictsAndForeignOwnerAreRejected() throws Exception {
        var first = homes.save(actor, null, null, "create", doc("安全首页"));
        String id = first.path("id").asText();
        assertEquals(json(first), json(homes.save(actor, null, null, "create", doc("安全首页"))));
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> homes.save(actor, null, null, "create", doc("不同内容")))
                        .status);
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> homes.save(actor, id, 9L, "stale", doc("过期")))
                        .status);
        var foreign =
                new Accounts.Actor(
                        "foreign",
                        actor.spaceId(),
                        actor.tenantId(),
                        "member",
                        "member",
                        false,
                        "",
                        "Foreign",
                        "",
                        "Space");
        assertEquals(
                404,
                assertThrows(ConfigurationStore.Failure.class, () -> homes.get(foreign, id))
                        .status);
    }

    @Test
    void homeCannotPublishVersionOfAnotherDocument() throws Exception {
        var a = homes.save(actor, null, null, "a", doc("甲"));
        var b = homes.save(actor, null, null, "b", doc("乙"));
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        homes.publish(
                                                actor,
                                                a.path("id").asText(),
                                                "wrong",
                                                node(
                                                        Map.of(
                                                                "versionId",
                                                                b.path("versionId").asText(),
                                                                "expectedRevision",
                                                                1))))
                        .status);
    }

    @Test
    void deletesCustomHomeAndProtectsBuiltinTemplates() throws Exception {
        homes.initialize(actor);
        var builtinId = node(homes.list(actor)).path("items").get(0).path("id").asText();
        var builtinFailure =
                assertThrows(
                        ConfigurationStore.Failure.class, () -> homes.delete(actor, builtinId));
        assertEquals(400, builtinFailure.status);
        assertEquals("BUILTIN_MOBILE_HOME_READONLY", builtinFailure.getMessage());

        var custom = homes.save(actor, null, null, "custom-del", doc("待删除首页"));
        String customId = custom.path("id").asText();
        homes.publish(
                actor,
                customId,
                "custom-del-pub",
                node(Map.of("versionId", custom.path("versionId").asText(), "expectedRevision", 1)));
        assertEquals(6, node(homes.list(actor)).path("items").size());

        homes.delete(actor, customId);
        assertEquals(5, node(homes.list(actor)).path("items").size());
        assertEquals(
                404,
                assertThrows(ConfigurationStore.Failure.class, () -> homes.get(actor, customId))
                        .status);
    }
}
