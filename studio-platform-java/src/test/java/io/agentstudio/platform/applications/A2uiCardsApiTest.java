package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

class A2uiCardsApiTest {
    private static final String SAMPLE_A2UI =
            """
            {"version":"1.0","createSurface":{"surfaceId":"ord","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json"}}
            {"version":"1.0","updateComponents":{"surfaceId":"ord","components":[{"id":"root","component":"Card","child":"t1"},{"id":"t1","component":"Text","text":{"@path":"/orderId"}}]}}
            {"version":"1.0","updateDataModel":{"surfaceId":"ord","path":"/","value":{"orderId":"ORD-1"}}}
            """
                    .strip();

    private Jdbc db;
    private Resources resources;
    private Accounts.Actor actor;
    private Accounts.Actor outsider;
    private A2uiCardsApi api;
    private AtomicReference<String> capturedPrompt;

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
        var ids = new Accounts(db, true).bootstrap("19900000319", "Controlled-a2ui-only", "卡片测试");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "卡片测试",
                        "19900000319",
                        "测试空间");
        resources = new Resources(db, new byte[32], Set.of());
        outsider =
                new Accounts.Actor(
                        "other-user",
                        actor.spaceId(),
                        actor.tenantId(),
                        "member",
                        "member",
                        true,
                        "",
                        "Other",
                        "",
                        "Space");
        capturedPrompt = new AtomicReference<>();
        api =
                new A2uiCardsApi(
                        resources,
                        (a, dep, prompt, context, key) -> {
                            capturedPrompt.set(prompt + "\n" + context);
                            return "```a2ui\n" + SAMPLE_A2UI + "\n```";
                        });
    }

    @Test
    void workspaceSettingsPersistAndValidateCoreComponentsAndColor() throws Exception {
        var defaults = api.getSettings(actor);
        assertEquals(0, defaults.path("revision").asInt());
        assertEquals("#2563eb", defaults.at("/settings/primaryColor").asText());
        assertEquals(18, defaults.at("/settings/allowedComponents").size());

        var saved =
                api.saveSettings(
                        actor,
                        null,
                        "s1",
                        node(
                                Map.of(
                                        "primaryColor",
                                        "#059669",
                                        "borderRadius",
                                        "lg",
                                        "density",
                                        "compact",
                                        "allowedComponents",
                                        List.of("Card", "Column", "Row", "Text", "Button"))));
        assertEquals(1, saved.path("revision").asInt());
        assertEquals("#059669", api.getSettings(actor).at("/settings/primaryColor").asText());
        assertEquals(5, api.getSettings(actor).at("/settings/allowedComponents").size());

        // Missing core component 'Column' must be rejected.
        assertEquals(
                "CORE_A2UI_COMPONENTS_REQUIRED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.validateSettings(
                                                node(
                                                        Map.of(
                                                                "primaryColor",
                                                                "#2563eb",
                                                                "borderRadius",
                                                                "md",
                                                                "density",
                                                                "comfortable",
                                                                "allowedComponents",
                                                                List.of("Card", "Row", "Text")))))
                        .getMessage());

        // Invalid hex color must be rejected.
        assertEquals(
                "INVALID_PRIMARY_COLOR",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.validateSettings(
                                                node(
                                                        Map.of(
                                                                "primaryColor",
                                                                "blue",
                                                                "borderRadius",
                                                                "md",
                                                                "density",
                                                                "comfortable",
                                                                "allowedComponents",
                                                                List.of(
                                                                        "Card",
                                                                        "Column",
                                                                        "Row",
                                                                        "Text")))))
                        .getMessage());
    }

    @Test
    void cardGuidesCrudIdempotencySafetyAndScopeIsolation() throws Exception {
        var doc =
                node(
                        Map.of(
                                "name",
                                "订单详情动态卡",
                                "category",
                                "order",
                                "description",
                                "查询订单详情时展示订单号与状态",
                                "sampleData",
                                Map.of("orderId", "ORD-1"),
                                "a2uiJsonl",
                                SAMPLE_A2UI));
        var created = api.saveCard(actor, null, null, "card-1", doc);
        assertEquals(created.path("id").asText(), api.saveCard(actor, null, null, "card-1", doc).path("id").asText());
        String id = created.path("id").asText();
        assertEquals(1, ((List<?>) api.listCards(actor).get("items")).size());
        assertTrue(((List<?>) api.listCards(outsider).get("items")).isEmpty());
        assertEquals(
                404,
                assertThrows(ConfigurationStore.Failure.class, () -> api.getCard(outsider, id))
                        .status);

        var updatedDoc = ((ObjectNode) doc.deepCopy()).put("name", "订单详情卡 v2");
        var updated = api.saveCard(actor, id, 1L, "card-2", updatedDoc);
        assertEquals(2, updated.path("revision").asInt());
        assertEquals("订单详情卡 v2", api.getCard(actor, id).at("/document/name").asText());

        // Stale revision rejected
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.saveCard(actor, id, 1L, "card-3", updatedDoc))
                        .status);

        // Unsafe URL rejected
        var unsafe =
                ((ObjectNode) doc.deepCopy())
                        .put(
                                "a2uiJsonl",
                                "{\"version\":\"1.0\",\"updateComponents\":{\"surfaceId\":\"s\",\"components\":[{\"id\":\"root\",\"component\":\"Image\",\"url\":\"javascript:alert(1)\"}]}}");
        assertEquals(
                "UNSAFE_A2UI_URL",
                assertThrows(ConfigurationStore.Failure.class, () -> api.validateCardGuide(unsafe))
                        .getMessage());

        api.deleteCard(actor, id);
        assertTrue(((List<?>) api.listCards(actor).get("items")).isEmpty());
    }

    @Test
    void generateCardEnforcesWorkspaceWhitelistAndCompilerInjectsWhitelistAndMountedGuides()
            throws Exception {
        api.saveSettings(
                actor,
                null,
                "whitelist",
                node(
                        Map.of(
                                "primaryColor",
                                "#2563eb",
                                "borderRadius",
                                "md",
                                "density",
                                "comfortable",
                                "allowedComponents",
                                List.of("Card", "Column", "Row", "Text", "Button"))));
        var guide =
                api.saveCard(
                        actor,
                        null,
                        null,
                        "order-guide",
                        node(
                                Map.of(
                                        "name",
                                        "订单详情动态卡",
                                        "category",
                                        "order",
                                        "description",
                                        "当查单工具返回订单信息时参考此卡片",
                                        "sampleData",
                                        Map.of("orderId", "ORD-1"),
                                        "a2uiJsonl",
                                        SAMPLE_A2UI)));

        var generated =
                api.generateCard(
                        actor,
                        "gen-1",
                        node(
                                Map.of(
                                        "deploymentId",
                                        UUID.randomUUID().toString(),
                                        "name",
                                        "订单详情动态卡",
                                        "scenario",
                                        "展示订单号和状态，带查看物流按钮",
                                        "sampleData",
                                        Map.of("orderId", "ORD-8842"))));
        assertTrue(generated.path("a2uiJsonl").asText().contains("createSurface"));
        assertTrue(capturedPrompt.get().contains("Card, Column, Row, Text, Button"));
        assertFalse(capturedPrompt.get().contains("Video"));

        // Verify DefinitionCompiler injects BOTH workspace whitelist and mounted Few-Shot guide.
        var catalog = JSON.createObjectNode();
        catalog.put("environmentId", "env-1");
        catalog.putArray("vaultIds");
        catalog.putArray("models")
                .addObject()
                .put("tenantId", actor.tenantId())
                .put("workspaceId", actor.spaceId())
                .put("userId", actor.userId())
                .put("id", "demo")
                .put("revision", "1")
                .putObject("configuration")
                .put("modelName", "demo-chat")
                .put("credentialRef", "MODEL_KEY")
                .put("baseUrl", "https://example.org/v1");
        var definition = (ObjectNode) JSON.readTree(ConfigurationApiTest.DEFINITION);
        var member = (ObjectNode) definition.at("/members/0");
        member.put("systemPrompt", "你是订单客服");
        member.putObject("model").put("id", "demo").put("revision", "1");
        String memberKey = member.path("key").asText();
        var presentation =
                definition.has("presentation")
                        ? (ObjectNode) definition.get("presentation")
                        : definition.putObject("presentation");
        var membersUi =
                presentation.has("members")
                        ? (ObjectNode) presentation.get("members")
                        : presentation.putObject("members");
        var ui =
                membersUi
                        .putObject(memberKey)
                        .put("role", "assistant")
                        .put("a2uiEnabled", true);
        ui.putArray("a2uiCardIds").add(guide.path("id").asText());
        var saved =
                JSON.createObjectNode()
                        .put("id", "app-a2ui")
                        .put("revision", "1")
                        .put(
                                "contentSha256",
                                ConfigurationStore.hash(JSON.writeValueAsString(definition)));
        saved.set("definition", definition);

        var compiled = new DefinitionCompiler(catalog, resources).compile(actor.principal(), saved);
        String system = compiled.path("system").asText();
        assertTrue(system.contains("[空间允许的组件白名单（仅可使用以下组件）]\nCard, Column, Row, Text, Button"));
        assertTrue(system.contains("[已挂载的业务卡片参考范例（Few-Shot）]"));
        assertTrue(system.contains("订单详情动态卡"));
        assertTrue(system.contains("当查单工具返回订单信息时参考此卡片"));
    }
}
