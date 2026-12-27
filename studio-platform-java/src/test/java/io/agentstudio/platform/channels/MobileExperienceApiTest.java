package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

/** Real platform mapping and delivery ledger with an isolated WebSocket gateway fixture. */
class MobileExperienceApiTest {
    @TempDir Path pins;
    PublishedExecutionTest fixture;
    MobileExperienceApi mobile;

    @BeforeEach
    void setup() throws Exception {
        fixture = new PublishedExecutionTest();
        fixture.pins = pins;
        fixture.setup();
        fixture.db.read(
                c -> {
                    c.createStatement()
                            .execute(
                                    "CREATE ALIAS JSON_VALUE FOR"
                                        + " 'io.agentstudio.platform.channels.MobileHomesTest.jsonValue'");
                    return null;
                });
        fixture.publish(1, 0);
    }

    private void useGateway() throws Exception {
        fixture.useMobileGateway();
        mobile = new MobileExperienceApi(fixture.resources, fixture.published);
    }

    @AfterEach
    void close() {
        if (fixture != null) fixture.stop();
    }

    JsonNode document(String name) {
        var d =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("kind", "mobile_home")
                        .put("name", name)
                        .put("applicationId", fixture.app)
                        .put("style", "chatgpt")
                        .put("title", name)
                        .put("description", "")
                        .put("inputPlaceholder", "输入消息")
                        .put("showHistory", true)
                        .put("showAttachments", false)
                        .put("showVoice", false);
        d.putArray("questions");
        d.putArray("cardVersionIds");
        return d;
    }

    JsonNode home(String name) throws Exception {
        var h = mobile.homes.save(fixture.actor, null, null, "create-" + name, document(name));
        mobile.homes.publish(
                fixture.actor,
                h.path("id").asText(),
                "publish-" + name,
                node(Map.of("versionId", h.path("versionId").asText(), "expectedRevision", 1)));
        return h;
    }

    @Test
    void gatewayOnlyHomeDoesNotBindOrSendToTheDirectService() throws Exception {
        mobile = new MobileExperienceApi(fixture.resources, fixture.published);
        String home = home("Gateway").get("id").asText();
        assertEquals("AGENT_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                () -> mobile.send(fixture.actor, home, "first", node(Map.of("input", "hello")))).getMessage());
        assertEquals(0, fixture.turns.get());
        assertTrue(fixture.resources.list(fixture.actor, MobileHomes.BINDING).isEmpty());
    }

    @Test
    void firstReceiptReplayAndLaterTurnsKeepOriginalPresentation() throws Exception {
        useGateway();
        var h = home("First");
        String id = h.path("id").asText();
        var first = mobile.send(fixture.actor, id, "first", node(Map.of("input", "hello")));
        String session = first.path("sessionId").asText();
        assertTrue(first.path("accepted").asBoolean());
        assertEquals("First", first.at("/presentation/document/title").asText());
        var revised = mobile.homes.save(fixture.actor, id, 1L, "edit", document("Second"));
        mobile.homes.publish(
                fixture.actor,
                id,
                "publish-new",
                node(
                        Map.of(
                                "versionId",
                                revised.path("versionId").asText(),
                                "expectedRevision",
                                2)));
        var replay = mobile.send(fixture.actor, id, "first", node(Map.of("input", "hello")));
        assertEquals(session, replay.path("sessionId").asText());
        assertEquals(1, fixture.turns.get());
        assertEquals(first.path("presentation"), replay.path("presentation"));
        var next =
                mobile.send(
                        fixture.actor,
                        id,
                        "next",
                        node(Map.of("input", "next", "sessionId", session)));
        assertEquals(first.path("presentation"), next.path("presentation"));
        assertEquals(2, fixture.turns.get());
    }

    @Test
    void sameRequestKeyAcrossHomesCannotMergeSessions() throws Exception {
        useGateway();
        var a = home("A");
        var b = home("B");
        var left =
                mobile.send(
                        fixture.actor,
                        a.path("id").asText(),
                        "same",
                        node(Map.of("input", "hello")));
        var right =
                mobile.send(
                        fixture.actor,
                        b.path("id").asText(),
                        "same",
                        node(Map.of("input", "hello")));
        assertNotEquals(left.path("sessionId"), right.path("sessionId"));
        assertEquals(2, fixture.turns.get());
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        mobile.send(
                                                fixture.actor,
                                                b.path("id").asText(),
                                                "cross",
                                                node(
                                                        Map.of(
                                                                "input",
                                                                "cross",
                                                                "sessionId",
                                                                left.path("sessionId").asText()))))
                        .status);
    }

    @Test
    void unknownDeliveryIsNotReplayedAndChangedInputConflicts() throws Exception {
        useGateway();
        var h = home("Unknown");
        String id = h.path("id").asText();
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        mobile.send(
                                                fixture.actor,
                                                id,
                                                "lost",
                                                node(Map.of("input", "unknown"))))
                        .status);
        int delivered = fixture.turns.get();
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        mobile.send(
                                                fixture.actor,
                                                id,
                                                "lost",
                                                node(Map.of("input", "unknown"))))
                        .status);
        assertEquals(delivered, fixture.turns.get());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        mobile.send(
                                                fixture.actor,
                                                id,
                                                "lost",
                                                node(Map.of("input", "different"))))
                        .status);
        assertEquals(delivered, fixture.turns.get());
    }
}
