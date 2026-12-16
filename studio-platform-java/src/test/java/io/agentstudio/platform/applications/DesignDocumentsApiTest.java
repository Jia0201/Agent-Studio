package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.util.*;

public class DesignDocumentsApiTest {
    Jdbc db;
    Resources resources;
    ConfigurationStore store;
    Accounts.Actor actor;
    DesignDocumentsApi api;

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
                                        + " 'io.agentstudio.platform.applications.DesignDocumentsApiTest.jsonValue'");
                    return null;
                });
        var ids = new Accounts(db, true).bootstrap("19900000311", "Controlled-design-only", "设计测试");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "设计测试",
                        "19900000311",
                        "测试空间");
        resources = new Resources(db, new byte[32], Set.of());
        store = new ConfigurationStore(ds);
        api = new DesignDocumentsApi(resources, store);
    }

    public static String jsonValue(String value, String path) throws Exception {
        var v = ConfigurationStore.JSON.readTree(value).path(path.substring(2));
        return v.isMissingNode() || v.isNull() ? null : v.asText();
    }

    ObjectNode template() {
        return (ObjectNode)
                node(
                        Map.of(
                                "kind",
                                "application_template",
                                "name",
                                "Controlled template",
                                "description",
                                "Reusable instructions",
                                "goal",
                                "Controlled goal",
                                "category",
                                "general",
                                "definition",
                                Map.of(
                                        "kind",
                                        "single",
                                        "templateKey",
                                        "single",
                                        "members",
                                        List.of(
                                                node(
                                                        Map.of(
                                                                "key",
                                                                "main",
                                                                "name",
                                                                "Original",
                                                                "role",
                                                                "assistant",
                                                                "systemPrompt",
                                                                "Controlled instructions",
                                                                "deploymentId",
                                                                com.fasterxml.jackson.databind.node
                                                                        .NullNode.instance,
                                                                "skillVersionIds",
                                                                List.of(),
                                                                "mcpConnectionIds",
                                                                List.of(),
                                                                "parameterSettings",
                                                                Map.of(
                                                                        "temperature",
                                                                        Map.of(
                                                                                "mode", "custom",
                                                                                "value", 0))))))));
    }

    @Test
    void legacyResultCardKindIsRejectedAfterA2uiMigration() {
        var legacyCard =
                node(
                        Map.of(
                                "kind",
                                "result_card",
                                "name",
                                "Legacy",
                                "description",
                                "Removed",
                                "type",
                                "fields",
                                "tone",
                                "neutral",
                                "fields",
                                List.of(Map.of("label", "结果", "path", "result")),
                                "sampleData",
                                Map.of("result", 0)));
        assertEquals(
                400,
                assertThrows(ConfigurationStore.Failure.class, () -> api.validate(legacyCard))
                        .status);
        assertEquals(
                400,
                assertThrows(ConfigurationStore.Failure.class, () -> api.list(actor, "result_card"))
                        .status);
    }

    @Test
    void templateSaveListAndVersionsIsolateScopeAndRejectPublish() throws Exception {
        var saved = api.save(actor, null, null, "tpl-create", template());
        String id = saved.path("id").asText();
        assertEquals(1, node(api.list(actor, "application_template")).path("items").size());
        assertEquals(1, node(api.versions(actor, id)).path("items").size());
        assertEquals(
                400,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.publish(
                                                actor,
                                                id,
                                                "publish-tpl",
                                                node(
                                                        Map.of(
                                                                "versionId",
                                                                saved.path("versionId").asText(),
                                                                "expectedRevision",
                                                                1))))
                        .status);
        for (var outsider :
                List.of(
                        new Accounts.Actor(
                                "other",
                                actor.spaceId(),
                                actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"),
                        new Accounts.Actor(
                                actor.userId(),
                                "other",
                                actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"),
                        new Accounts.Actor(
                                actor.userId(),
                                actor.spaceId(),
                                "other",
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"))) {
            assertTrue(node(api.list(outsider, "application_template")).path("items").isEmpty());
            assertNull(api.kind(outsider, id));
            assertEquals(
                    404,
                    assertThrows(ConfigurationStore.Failure.class, () -> api.get(outsider, id))
                            .status);
        }
    }

    @Test
    void mobileResourcesAreLeftForMobileHandler() throws Exception {
        var homes = new io.agentstudio.platform.channels.MobileHomes(resources);
        homes.initialize(actor);
        var home = node(homes.list(actor)).path("items").get(0);
        assertNull(api.kind(actor, home.path("id").asText()));
    }

    @Test
    void templateSupportsMissingModelButCopyCannotExecuteAndClearsBindings(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path output) throws Exception {
        var saved = api.save(actor, null, null, "template", template());
        var input =
                node(Map.of("versionId", saved.path("versionId").asText(), "name", "Copied agent"));
        var copied = api.useTemplate(actor, saved.path("id").asText(), "copy", input);
        assertEquals(copied, api.useTemplate(actor, saved.path("id").asText(), "copy", input));
        assertEquals(1, store.list(actor.principal()).size());
        var config = store.get(actor.principal(), copied.path("applicationId").asText(), null);
        assertEquals("Copied agent", config.at("/definition/name").asText());
        assertTrue(config.at("/definition/members/0/model").isNull());
        assertTrue(config.at("/definition/members/0/parameters").isEmpty());
        assertTrue(config.at("/definition/members/0/skills").isEmpty());
        assertTrue(config.at("/definition/members/0/mcpBindings").isEmpty());
        assertEquals(
                "off", config.at("/definition/presentation/members/main/memoryWrite").asText());
        assertEquals(
                "MODEL_REQUIRED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        CompilerFixture.create(node(Map.of()), output)
                                                .compile(actor.principal(), config))
                        .getMessage());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.useTemplate(
                                                actor,
                                                saved.path("id").asText(),
                                                "copy",
                                                node(
                                                        Map.of(
                                                                "versionId",
                                                                saved.path("versionId").asText(),
                                                                "name",
                                                                "Different"))))
                        .status);
    }

    @Test
    void templateRejectsPrivateModelsToolsAndAssetReferences() {
        for (String field : List.of("skillVersionIds", "mcpConnectionIds", "memoryResourceIds")) {
            var t = template();
            ((ObjectNode) t.at("/definition/members/0"))
                    .putArray(field)
                    .add(UUID.randomUUID().toString());
            assertEquals(
                    "TEMPLATE_PRIVATE_BINDING",
                    assertThrows(ConfigurationStore.Failure.class, () -> api.validate(t))
                            .getMessage());
        }
        var model = template();
        ((ObjectNode) model.at("/definition/members/0"))
                .put("deploymentId", UUID.randomUUID().toString());
        assertEquals(
                "TEMPLATE_PRIVATE_BINDING",
                assertThrows(ConfigurationStore.Failure.class, () -> api.validate(model))
                        .getMessage());
        var icon = template();
        ((ObjectNode) icon.path("definition"))
                .putObject("icon")
                .put("kind", "upload")
                .put("assetId", UUID.randomUUID().toString());
        assertEquals(
                "TEMPLATE_PRIVATE_BINDING",
                assertThrows(ConfigurationStore.Failure.class, () -> api.validate(icon))
                        .getMessage());
    }

    @Test
    void templateRefinementsRejectInvalidTopologyAndContext() {
        var wrong = template();
        ((ObjectNode) wrong.path("definition")).put("kind", "multi");
        assertEquals(
                "INVALID_TEAM_MODE",
                assertThrows(ConfigurationStore.Failure.class, () -> api.validate(wrong))
                        .getMessage());
        var context = template();
        ((ObjectNode) context.at("/definition/members/0"))
                .putObject("contextPolicy")
                .put("triggerRatio", .5)
                .put("reserveRatio", .6)
                .put("toolResultLimit", 100);
        assertEquals(
                "INVALID_CONTEXT_POLICY",
                assertThrows(ConfigurationStore.Failure.class, () -> api.validate(context))
                        .getMessage());
        var target = template();
        ((ObjectNode) target.at("/definition/members/0")).putArray("allowTargets").add("main");
        assertEquals(
                "INVALID_DELEGATION_TARGET",
                assertThrows(ConfigurationStore.Failure.class, () -> api.validate(target))
                        .getMessage());
    }

    @Test
    void unrelatedMobilePostRestoresBodyForNextHandler() throws Exception {
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/studio/design-documents",
                exchange -> {
                    try {
                        var result = api.handle(exchange, actor);
                        assertNull(result);
                        byte[] bytes =
                                ConfigurationStore.JSON.writeValueAsBytes(HttpApi.body(exchange));
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    } catch (Throwable error) {
                        exchange.sendResponseHeaders(500, -1);
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        try {
            var body = node(Map.of("kind", "mobile_home", "name", "Delegated body"));
            var request =
                    java.net.http.HttpRequest.newBuilder(
                                    java.net.URI.create(
                                            "http://127.0.0.1:"
                                                    + server.getAddress().getPort()
                                                    + "/api/studio/design-documents"))
                            .header("Content-Type", "application/json")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json(body)))
                            .build();
            var result =
                    java.net.http.HttpClient.newHttpClient()
                            .send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, result.statusCode());
            assertEquals(body, ConfigurationStore.JSON.readTree(result.body()));
        } finally {
            server.stop(0);
        }
    }
}
