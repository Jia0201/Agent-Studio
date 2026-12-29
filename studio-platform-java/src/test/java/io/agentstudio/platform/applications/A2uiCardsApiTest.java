package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchApi;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class A2uiCardsApiTest {
    private static final String SAMPLE_A2UI =
            """
            {"version":"1.0","createSurface":{"surfaceId":"ord","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json"}}
            {"version":"1.0","updateComponents":{"surfaceId":"ord","components":[{"id":"root","component":"Card","child":"t1"},{"id":"t1","component":"Text","text":{"@path":"/orderId"}}]}}
            {"version":"1.0","updateDataModel":{"surfaceId":"ord","path":"/","value":{"orderId":"ORD-1"}}}
            """
                    .strip();
    private static final String SPLIT_A2UI =
            """
            {"version":"1.0","createSurface":{"surfaceId":"s","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json","metadata":{"extensions":{"studioCard":{"primaryColor":"#ffeeff","layout":"split","leftPercent":30}}}}}
            {"version":"1.0","updateComponents":{"surfaceId":"s","components":[{"id":"root","component":"Column","children":["heading","values"]},{"id":"heading","component":"Row","children":["title","date"]},{"id":"title","component":"Text","text":"营业额"},{"id":"date","component":"Text","text":"本周"},{"id":"values","component":"Row","children":["left","right"]},{"id":"left","component":"Column","children":["sales"]},{"id":"right","component":"Column","children":["orders"]},{"id":"sales","component":"Text","text":{"@path":"/sales"}},{"id":"orders","component":"Text","text":{"@path":"/count"}}]}}
            {"version":"1.0","updateDataModel":{"surfaceId":"s","path":"/","value":{"sales":809,"count":32}}}
            """
                    .strip();

    private static JsonNode examples() throws Exception {
        return JSON.readTree(Files.readString(Path.of("../studio-contracts/fixtures/a2ui-card-generation.json")));
    }

    private Jdbc db;
    private final String password = "Test-" + UUID.randomUUID();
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
        var ids = new Accounts(db, true).bootstrap("19900000319", password, "卡片测试");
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
                        (a, dep, prompt, context, key, evidence) -> {
                            capturedPrompt.set(prompt + "\n" + context);
                            return "```a2ui\n" + SAMPLE_A2UI + "\n```";
                        });
    }

    @Test
    void forwardsOnlyTheBusinessConversationIdToTheRuntimeAndKeepsRequestKeysPerTurn() throws Exception {
        var inputs = examples().path("valid");
        var first = inputs.get(inputs.size() - 2);
        var followUp = inputs.get(inputs.size() - 1);
        var conversation = first.required("conversationId").asText();
        var turns = new ArrayList<A2uiCardsApi.DesignTurn>();
        var designer = new A2uiCardsApi(resources, (a, deployment, prompt, context, turn, evidence) -> {
            turns.add(turn);
            assertFalse(context.contains(conversation));
            assertFalse(context.contains(deployment));
            if (turns.size() == 1) return "{\"reply\":\"由谁使用？\"}";
            if (turns.size() == 2) {
                assertTrue(context.contains(followUp.path("scenario").asText()));
                assertFalse(context.contains(first.path("scenario").asText()));
            }
            return SAMPLE_A2UI;
        });
        var clarification = designer.generateCard(actor, "start", first);
        assertEquals(clarification, designer.generateCard(actor, "start", first));
        designer.generateCard(actor, "answer", followUp);
        designer.generateCard(actor, "legacy", inputs.get(0));
        assertEquals(3, turns.size());
        assertEquals(conversation, turns.get(0).conversationId());
        assertEquals(conversation, turns.get(1).conversationId());
        assertNotEquals(turns.get(0).key(), turns.get(1).key());
        assertNull(turns.get(2).conversationId());
    }

    @Test
    void dialogueIsReadOnlyAndReplaysOnlyPublicStepsFromThisRun() throws Exception {
        var examples = JSON.readTree(Files.readString(Path.of("../studio-contracts/fixtures/a2ui-card-dialogue.json")));
        var reply = examples.at("/valid/0");
        var assistant = new A2uiCardsApi(resources, (a, deployment, prompt, context, key, evidence) -> {
            assertTrue(prompt.contains("追问"));
            evidence.put("runner", "harness").putArray("agentSteps").addObject()
                    .put("step", "agent").put("kind", "tool_start").put("tool", "load_skill_through_path")
                    .put("at", "2026-12-26T02:10:12Z").put("seq", "3");
            evidence.putArray("records").addObject().put("step", "validated");
            return reply.toString();
        });
        var result = assistant.generateCard(actor, "discuss", examples().at("/valid/1"));
        assertEquals(reply.get("reply"), result.get("reply"));
        assertEquals("load_skill_through_path", result.at("/agentSteps/0/tool").asText());
        assertEquals(2, result.size());
        assertEquals(result, new A2uiGenerationReceipt(resources, actor, "discuss").read());
        for (var bad : examples.path("invalid"))
            assertThrows(ConfigurationStore.Failure.class, () -> A2uiCardDesigner.answer(
                    bad.toString(), JSON.createObjectNode(), JSON.createObjectNode(), A2uiCardsApi.ALL_BASIC_COMPONENTS));
    }

    @Test
    void designContractCanStartWithoutSampleThenRefineWithExplicitColorsAndProportions()
            throws Exception {
        var examples = examples();
        for (JsonNode invalid : examples.path("invalid")) {
            assertEquals(400, assertThrows(ConfigurationStore.Failure.class,
                    () -> api.generateCard(actor, "invalid", invalid)).status);
        }
        assertNull(capturedPrompt.get());
        var first = api.generateCard(actor, "new-card", examples.at("/valid/0"));
        assertFalse(first.has("rawText"));
        assertTrue(capturedPrompt.get().contains("示例"));
        assertTrue(capturedPrompt.get().contains("生成订单卡"));

        var refine = new A2uiCardsApi(resources, (a, dep, prompt, context, key, evidence) -> {
            capturedPrompt.set(prompt + "\n" + context);
            return "private reasoning\n```a2ui\n" + SPLIT_A2UI + "\n```";
        });
        var response = refine.generateCard(actor, "refine", examples.at("/valid/1"));
        assertFalse(response.toString().contains("private reasoning"));
        assertTrue(capturedPrompt.get().contains("周报"));
        assertTrue(capturedPrompt.get().contains("左侧突出营业额"));
        assertTrue(capturedPrompt.get().contains("#154d69"));
        assertTrue(capturedPrompt.get().contains("#2563eb"));
        assertTrue(capturedPrompt.get().contains("studioCard"));
        var lines = response.path("a2uiJsonl").asText().lines().toList();
        assertEquals(examples.at("/valid/1/design"),
                JSON.readTree(lines.get(0)).at("/createSurface/metadata/extensions/studioCard"));
        var components = JSON.readTree(lines.get(1)).at("/updateComponents/components");
        assertFalse(components.get(2).has("weight"));
        assertFalse(components.get(3).has("weight"));
        assertEquals(60, components.at("/5/weight").asInt());
        assertEquals(40, components.at("/6/weight").asInt());
        assertTrue(((List<?>) api.listCards(actor).get("items")).isEmpty());

        // A subsequent content edit can omit colors. Keep the prior palette without forcing
        // this request to repeat the design fields.
        var followUp = ((ObjectNode) examples.at("/valid/0").deepCopy())
                .put("currentJsonl", response.path("a2uiJsonl").asText())
                .put("instruction", "保留配色，把内容改为纵向排列");
        followUp.putObject("design").put("layout", "stack");
        var revised = api.generateCard(actor, "switch-layout", followUp);
        var palette = JSON.readTree(revised.path("a2uiJsonl").asText().lines().findFirst().orElseThrow())
                .at("/createSurface/metadata/extensions/studioCard");
        assertEquals("stack", palette.path("layout").asText());
        assertEquals("#154d69", palette.path("primaryColor").asText());
        assertFalse(palette.has("leftPercent"));
    }

    @Test
    void visualBriefKeepsExplicitStyleAndRealChartValues() throws Exception {
        var request = (ObjectNode) examples().at("/valid/0");
        request.put("scenario", "用紫色突出每日退款金额");
        request.putObject("design").put("visual", "trend").put("primaryColor", "#8345ad");
        var series = request.putObject("sampleData").putArray("refunds").add(5).add(0).add(8.2);
        var data = JSON.createObjectNode().put("label", "退款金额").put("value", 0);
        data.set("series", series);
        data.putArray("captions").add("周一").add("周二").add("周三");
        var designer = new A2uiCardsApi(resources, (a, deployment, prompt, context, key, evidence) -> {
            capturedPrompt.set(prompt);
            return visualCard("spotlight", data);
        });
        var result = designer.generateCard(actor, "visual-refund", request);
        var messages = result.path("a2uiJsonl").asText().lines().toList();
        assertEquals(request.get("design"),
                JSON.readTree(messages.get(0)).at("/createSurface/metadata/extensions/studioCard"));
        assertEquals(data, JSON.readTree(messages.get(2)).at("/updateDataModel/value/studioVisual"));
        for (String word : List.of("delivery", "receipt", "trend", "spotlight", "plain",
                "studioVisual", "activeStep", "series", "captions", "不得编造"))
            assertTrue(capturedPrompt.get().contains(word), word);

        request.withObjectProperty("design").put("visual", "customHtml");
        assertEquals("INVALID_GENERATE_REQUEST", assertThrows(ConfigurationStore.Failure.class,
                () -> designer.generateCard(actor, "unsupported", request)).getMessage());
    }

    private static String visualCard(String visual, JsonNode data) throws Exception {
        var lines = SAMPLE_A2UI.lines().toList();
        var create = JSON.readTree(lines.get(0));
        if (visual != null)
            ((ObjectNode) create.get("createSurface")).putObject("metadata")
                    .putObject("extensions").putObject("studioCard").put("visual", visual);
        var update = JSON.readTree(lines.get(2));
        ((ObjectNode) update.at("/updateDataModel/value")).set("studioVisual", data);
        return create + "\n" + lines.get(1) + "\n" + update;
    }

    @Test
    void visualExtensionIsOptionalBoundedAndIndependentOfLegacyData() throws Exception {
        var delivery = JSON.createObjectNode().put("label", "配送").put("activeStep", 0);
        delivery.putArray("steps").add("已发货").add("已送达");
        assertDoesNotThrow(() -> A2uiCardDesigner.validateGuide(visualCard("delivery", delivery), null));
        for (String visual : List.of("receipt", "spotlight", "plain"))
            assertDoesNotThrow(() -> A2uiCardDesigner.validateGuide(
                    visualCard(visual, JSON.createObjectNode().put("value", "￥0").put("detail", "")), null));
        // This key may be an unrelated business field on an older card.
        assertDoesNotThrow(() -> A2uiCardDesigner.validateGuide(
                visualCard(null, JSON.createArrayNode()), null));
        for (JsonNode invalid : List.of(
                delivery.deepCopy().put("activeStep", 2),
                delivery.deepCopy().put("activeStep", -1),
                JSON.readTree("{\"steps\":[\"已发货\"]}"),
                JSON.readTree("{\"series\":[2,4],\"captions\":[\"今天\"]}"),
                JSON.readTree("{\"series\":[1,\"9\"]}"),
                JSON.createObjectNode().put("label", "字".repeat(25)),
                JSON.createObjectNode().put("style", "color:red"))) {
            String visual = invalid.has("series") ? "trend" : "delivery";
            String raw = visualCard(visual, invalid);
            assertEquals("INVALID_A2UI_DESIGN", assertThrows(ConfigurationStore.Failure.class,
                    () -> A2uiCardDesigner.answer(raw, JSON.createObjectNode(), JSON.createObjectNode(),
                            A2uiCardsApi.ALL_BASIC_COMPONENTS)).getMessage());
            assertEquals("INVALID_A2UI_DESIGN", assertThrows(ConfigurationStore.Failure.class,
                    () -> A2uiCardDesigner.validateGuide(raw, null)).getMessage());
        }
    }

    @Test
    void aPairOfTitlesIsNotAProportionalDataRow() throws Exception {
        var titles = SAMPLE_A2UI.replace("\"component\":\"Card\",\"child\":\"t1\"",
                "\"component\":\"Row\",\"children\":[\"t1\",\"t2\"]},"
                        + "{\"id\":\"t2\",\"component\":\"Text\",\"text\":\"标题\"");
        var titlesOnly = new A2uiCardsApi(resources, (a, dep, prompt, context, key, evidence) -> titles);
        assertEquals("INVALID_A2UI_SPLIT", assertThrows(ConfigurationStore.Failure.class,
                () -> titlesOnly.generateCard(actor, "titles", examples().at("/valid/1"))).getMessage());
    }

    @Test
    void rejectsCredentialFieldsInSamplesAndEmbeddedDraftDataBeforeDispatch() throws Exception {
        var request = (ObjectNode) examples().at("/valid/0");
        String marker = UUID.randomUUID().toString();
        request.putObject("sampleData").put("apiKey", marker);
        assertEquals("USE_CREDENTIAL_REFERENCE", assertThrows(ConfigurationStore.Failure.class,
                () -> api.generateCard(actor, "blocked", request)).getMessage());
        request.remove("sampleData");
        request.put("currentJsonl", SAMPLE_A2UI.replace("\"orderId\":\"ORD-1\"",
                "\"password\":\"" + marker + "\""));
        assertEquals("USE_CREDENTIAL_REFERENCE", assertThrows(ConfigurationStore.Failure.class,
                () -> api.generateCard(actor, "blocked", request)).getMessage());
        assertNull(capturedPrompt.get());
    }

    @Test
    void authenticatedHttpChecksReceiptsWithoutGeneratingAndPublishesOnlyAnExplicitRevision() throws Exception {
        String origin = "http://127.0.0.1:5180";
        var core = new WorkbenchFixture(new Accounts(db, true), resources, Set.of(origin), false).build();
        var workbench = new WorkbenchApi(core.identity(), core.directories(), core.resources(),
                core.consumers(), List.of(api::handle), core.models(), core.externalAgents());
        try (var server = new PlatformServer(0, new ConfigurationStore(db.source),
                Map.of(), null, workbench)) {
            server.start();
            var root = URI.create("http://127.0.0.1:" + server.port() + "/api/");
            var endpoint = root.resolve("studio/a2ui/cards/generate");
            var client = HttpClient.newBuilder()
                    .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
            var get = HttpRequest.newBuilder(endpoint).header("Idempotency-Key", "read-only").GET();
            var handler = HttpResponse.BodyHandlers.ofString();
            assertEquals(401, client.send(get.build(), handler).statusCode());
            var captcha = client.send(HttpRequest.newBuilder(root.resolve("auth/captcha")).build(), handler);
            var login = node(Map.of("phone", "19900000319", "password", password, "captcha", "T3ST",
                    "challengeId", JSON.readTree(captcha.body()).path("challengeId").asText()));
            var authenticate = HttpRequest.newBuilder(root.resolve("auth/login/password"))
                    .header("Origin", origin).header("X-Studio-Request", "1")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(login.toString())).build();
            assertEquals(200, client.send(authenticate, handler).statusCode());
            assertEquals(400, client.send(HttpRequest.newBuilder(endpoint).build(), handler).statusCode());
            assertEquals(400, client.send(get.copy().header("Idempotency-Key", "b").build(), handler).statusCode());
            assertEquals(400, client.send(get.copy().setHeader("Idempotency-Key", "bad.key").build(), handler).statusCode());
            assertEquals(400, client.send(get.copy().uri(URI.create(endpoint + "?spaceId=other")).build(),
                    handler).statusCode());
            var before = client.send(get.build(), handler);
            assertEquals(404, before.statusCode());
            assertEquals("A2UI_GENERATION_NOT_FOUND", JSON.readTree(before.body()).path("error").asText());
            assertTrue(before.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
            assertNull(capturedPrompt.get());
            assertTrue(receipts().isEmpty());
            var post = get.copy().header("Origin", origin).header("X-Studio-Request", "1")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(examples().at("/valid/0").toString()));
            var created = client.send(post.build(), handler);
            assertEquals(200, created.statusCode());
            assertNotNull(capturedPrompt.getAndSet(null));
            var saved = receipts();
            assertEquals(1, saved.size());
            var after = client.send(get.build(), handler);
            assertEquals(200, after.statusCode());
            assertTrue(after.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
            assertEquals(JSON.readTree(created.body()), JSON.readTree(after.body()));
            assertNull(capturedPrompt.get());
            assertEquals(saved, receipts());
            verifyPublicationHttp(client, root, origin);
        }
    }

    private void verifyPublicationHttp(HttpClient client, URI root, String origin) throws Exception {
        var handler = HttpResponse.BodyHandlers.ofString();
        var draft = api.saveCard(actor, null, null, "http-draft", card("Freight", "order"));
        var url = root.resolve("studio/a2ui/cards/" + draft.path("id").asText() + "/publish");
        var write = HttpRequest.newBuilder(url).POST(HttpRequest.BodyPublishers.noBody());
        assertEquals(403, client.send(write.build(), handler).statusCode());
        write.header("Origin", origin).header("X-Studio-Request", "1");
        assertEquals(400, client.send(write.build(), handler).statusCode());
        write.header("Idempotency-Key", "http-release");
        assertEquals(400, client.send(write.build(), handler).statusCode());
        write.header("If-Match", "1");
        assertEquals(400, client.send(write.copy().header("If-Match", "2").build(), handler).statusCode());
        assertEquals(400, client.send(write.copy().header("Idempotency-Key", "b").build(), handler).statusCode());
        assertEquals(400, client.send(write.copy().POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                handler).statusCode());
        var publication = client.send(write.build(), handler);
        assertEquals(200, publication.statusCode());
        assertEquals("published", JSON.readTree(publication.body()).path("status").asText());
        var read = root.resolve("studio/a2ui/cards?page=1&pageSize=6&search=freight&status=published");
        var result = client.send(HttpRequest.newBuilder(read).build(), handler);
        assertEquals(200, result.statusCode());
        assertEquals(JSON.readTree(publication.body()), JSON.readTree(result.body()).at("/items/0"));
    }

    private List<Map<String, Object>> receipts() throws Exception {
        return db.read(c -> Jdbc.rows(c, "SELECT request_key,digest,response_json FROM"
                + " studio_biz_request_view ORDER BY request_key"));
    }

    @Test
    void receiptLookupIsScopedAndReplaysOnlyTheRecordedOutcome() throws Exception {
        var request = examples().at("/valid/0");
        var first = api.generateCard(actor, "known", request);
        assertEquals(first, new A2uiGenerationReceipt(resources, actor, "known").read());
        var otherSpace = new Accounts.Actor(actor.userId(), "another-space", actor.tenantId(),
                "member", "member", false, "", "", "", "");
        var otherTenant = new Accounts.Actor(actor.userId(), actor.spaceId(), "another-tenant",
                "member", "member", false, "", "", "", "");
        for (var other : List.of(outsider, otherSpace, otherTenant)) {
            var missing = assertThrows(ConfigurationStore.Failure.class,
                    () -> new A2uiGenerationReceipt(resources, other, "known").read());
            assertEquals(404, missing.status);
            assertEquals("A2UI_GENERATION_NOT_FOUND", missing.getMessage());
        }
        var invalid = new A2uiCardsApi(resources, (a, deployment, prompt, context, key, evidence) -> "invalid");
        var failed = assertThrows(ConfigurationStore.Failure.class,
                () -> invalid.generateCard(actor, "failed", request));
        var saved = receipts();
        var recorded = assertThrows(ConfigurationStore.Failure.class,
                () -> new A2uiGenerationReceipt(resources, actor, "failed").read());
        assertEquals(failed.status, recorded.status);
        assertEquals(failed.getMessage(), recorded.getMessage());
        assertEquals(saved, receipts());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unknownAndRepeatedDeliveriesCannotRunTheModelAgain(boolean gatewayTimeout) throws Exception {
        var request = examples().at("/valid/0");
        var count = new AtomicInteger();
        var generator = new A2uiCardsApi(resources, (a, dep, prompt, context, key, evidence) -> {
            if (count.incrementAndGet() == 1) return SAMPLE_A2UI;
            if (gatewayTimeout) throw new ConfigurationStore.Failure(504, "BUILDER_RESULT_TIMEOUT");
            throw new java.io.IOException("upstream unavailable");
        });
        var first = generator.generateCard(actor, "once", request);
        assertEquals(first, generator.generateCard(actor, "once", request));
        var changed = ((ObjectNode) request.deepCopy()).put("scenario", "修改");
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ConfigurationStore.Failure.class,
                () -> generator.generateCard(actor, "once", changed)).getMessage());
        for (int attempt = 0; attempt < 2; attempt++) {
            var failure = assertThrows(ConfigurationStore.Failure.class,
                    () -> generator.generateCard(actor, "unknown", request));
            assertEquals(409, failure.status);
            assertEquals("BUILDER_DELIVERY_RESULT_UNKNOWN", failure.getMessage());
            var pending = assertThrows(ConfigurationStore.Failure.class,
                    () -> new A2uiGenerationReceipt(resources, actor, "unknown").read());
            assertEquals(409, pending.status);
            assertEquals("BUILDER_DELIVERY_RESULT_UNKNOWN", pending.getMessage());
        }
        assertEquals(2, count.get());
        var receipt = db.read(c -> Jdbc.one(c,
                "SELECT response_json FROM studio_biz_request_view WHERE actor_id=? AND request_key=?",
                actor.userId(), "once"));
        assertFalse(Jdbc.text(receipt, "response_json").contains("ORD-1"));
    }

    @Test
    void generationAndSaveEnforceDesignAndComponentPolicy() throws Exception {
        var examples = examples();
        assertEquals("INVALID_A2UI_SPLIT", assertThrows(ConfigurationStore.Failure.class,
                () -> api.generateCard(actor, "no-data-row", examples.at("/valid/1"))).getMessage());
        var malicious = SPLIT_A2UI.replace("\"leftPercent\":30", "\"css\":\"position:fixed\"");
        var badDesign = new A2uiCardsApi(resources, (a, dep, prompt, context, key, evidence) -> malicious);
        assertEquals("INVALID_A2UI_DESIGN", assertThrows(ConfigurationStore.Failure.class,
                () -> badDesign.generateCard(actor, "bad-design", examples.at("/valid/0"))).getMessage());
        var guide = JSON.createObjectNode().put("name", "测试").put("description", "测试场景")
                .put("a2uiJsonl", malicious);
        assertEquals("INVALID_A2UI_DESIGN", assertThrows(ConfigurationStore.Failure.class,
                () -> api.saveCard(actor, null, null, "bad-design", guide)).getMessage());
        api.saveSettings(actor, null, "limits", node(Map.of(
                "allowedComponents", List.of("Card", "Column", "Row", "Text"))));
        var blocked = SAMPLE_A2UI.replace("\"component\":\"Text\"", "\"component\":\"Image\"");
        var badComponent = new A2uiCardsApi(resources, (a, dep, prompt, context, key, evidence) -> blocked);
        assertEquals("A2UI_COMPONENT_NOT_ALLOWED", assertThrows(ConfigurationStore.Failure.class,
                () -> badComponent.generateCard(actor, "bad-component", examples.at("/valid/0"))).getMessage());
        guide.put("a2uiJsonl", blocked);
        assertEquals("A2UI_COMPONENT_NOT_ALLOWED", assertThrows(ConfigurationStore.Failure.class,
                () -> api.saveCard(actor, null, null, "bad-component", guide)).getMessage());
        assertTrue(((List<?>) api.listCards(actor).get("items")).isEmpty());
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
        assertEquals("draft", created.path("status").asText());
        assertTrue(created.path("canEdit").asBoolean());
        assertTrue(created.path("publishedRevision").isNull());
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
    void scopedDirectoryFiltersVisibleNamesAndPagesAfterSorting() throws Exception {
        var first = api.saveCard(actor, null, null, "one", card("A_100%! 快递", "order"));
        api.saveCard(actor, null, null, "two", card("AX100X 客服", "order"));
        api.saveCard(actor, null, null, "three", card("快递退款", "approval"));
        var recent = api.saveCard(actor, first.get("id").asText(), 1L, "newest", first.get("document"));
        assertEquals(12, node(api.listCards(actor, Map.of("page", "1"))).path("pageSize").asInt());
        assertEquals(3, node(api.listCards(actor, Map.of("pageSize", "100"))).path("items").size());
        assertFalse(node(api.listCards(actor, Map.of())).has("pageSize"));
        assertFalse(node(api.listCards(actor, Map.of("publishedOnly", "true"))).has("pageSize"));
        var page = node(api.listCards(actor, Map.of("page", "1", "pageSize", "2")));
        assertEquals(3, page.path("total").intValue());
        assertEquals(2, page.path("items").size());
        assertEquals(recent.get("id"), page.at("/items/0/id"));
        assertEquals(1, page.path("page").intValue());
        assertEquals(2, page.path("pageSize").intValue());
        var second = node(api.listCards(actor, Map.of("page", "2", "pageSize", "2")));
        assertEquals(3, second.path("total").intValue());
        assertEquals(1, second.path("items").size());
        assertEquals("AX100X 客服", second.at("/items/0/document/name").asText());
        assertEquals(1, node(api.listCards(actor, Map.of("search", "_100%!"))).path("total").asInt());
        assertEquals(1, node(api.listCards(actor, Map.of("search", "a_", "category", "order",
                "status", "draft"))).path("total").asInt());
        assertEquals(0, node(api.listCards(actor, Map.of("search", "只在描述"))).path("total").asInt());
        assertEquals(0, node(api.listCards(actor, Map.of("page", "99"))).path("items").size());
        for (var query : List.of(Map.of("page", "0"), Map.of("pageSize", "101"),
                Map.of("page", "999999999999999"), Map.of("pageSize", "-1"),
                Map.of("category", "any"), Map.of("status", "all"), Map.of("tenantId", "other")))
            assertEquals("INVALID_CARD_QUERY", assertThrows(ConfigurationStore.Failure.class,
                    () -> api.listCards(actor, query)).getMessage());
    }

    private static ObjectNode card(String name, String category) {
        return JSON.createObjectNode().put("name", name).put("description", "只在描述")
                .put("category", category).put("a2uiJsonl", SAMPLE_A2UI);
    }

    private void addMember() throws Exception {
        db.tx(c -> {
            db.schema.createAccount(c, outsider.userId(), "+8619900000320", "unused", "Member",
                    false, System.currentTimeMillis());
            Jdbc.update(c, "INSERT INTO studio_org_tenant_member_view"
                    + " (tenant_id,user_id,role,enabled) VALUES (?,?,'member',TRUE)",
                    actor.tenantId(), outsider.userId());
            Jdbc.update(c, "INSERT INTO studio_org_space_member_view"
                    + " (space_id,user_id,role,enabled) VALUES (?,?,'member',TRUE)",
                    actor.spaceId(), outsider.userId());
            return null;
        });
    }

    @Test
    void publicationIsScopedToMembersAndSubsequentDraftsRemainPrivate() throws Exception {
        addMember();
        var catalog = new ExecutionResources(resources);
        var draft = api.saveCard(actor, null, null, "initial", card("包裹", "order"));
        String id = draft.path("id").asText();
        assertTrue(node(api.listCards(outsider)).path("items").isEmpty());
        assertNull(catalog.attachedCard(actor.principal(), id));
        assertNull(catalog.attachedCard(outsider.principal(), id));
        assertEquals(404, assertThrows(ConfigurationStore.Failure.class, () -> api.getCard(outsider, id)).status);
        var published = api.publishCard(actor, id, 1, "release");
        assertEquals("published", published.path("status").asText());
        assertEquals(2, published.path("publishedRevision").asInt());
        assertEquals(Jdbc.json(published), Jdbc.json(api.publishCard(actor, id, 1, "release")));
        assertEquals(published, api.publishCard(actor, id, 2, "no-change"));
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ConfigurationStore.Failure.class,
                () -> api.publishCard(actor, id, 2, "release")).getMessage());
        assertEquals("RESOURCE_VERSION_CONFLICT", assertThrows(ConfigurationStore.Failure.class,
                () -> api.publishCard(actor, id, 1, "stale")).getMessage());
        var modified = api.saveCard(actor, id, 2L, "work", card("尚未发布", "analytics"));
        var tools = new io.agentstudio.platform.resources.WorkspaceTools(resources);
        for (var reader : List.of(actor, outsider)) {
            var scope = JSON.createObjectNode().put("tenantId", reader.tenantId())
                    .put("workspaceId", reader.spaceId()).put("userId", reader.userId());
            var request = scope.deepCopy().put("tool", "studio_list_cards");
            var query = request.putObject("arguments").put("query", "包裹");
            var found = tools.read(scope, request);
            assertEquals(1, found.get("total").asInt());
            assertEquals(JSON.createObjectNode().put("cardId", id).put("name", "包裹").put("category", "order"),
                    found.at("/items/0"));
            query.put("page", 2);
            var empty = tools.read(scope, request);
            assertEquals(1, empty.get("total").asInt());
            assertTrue(empty.get("items").isEmpty());
            query.put("page", 1).put("query", "尚未发布");
            assertEquals(0, tools.read(scope, request).get("total").asInt());
        }
        assertEquals("modified", modified.path("status").asText());
        assertEquals(published.get("versionId"), modified.get("publishedVersionId"));
        assertEquals(published.get("updatedAt"), modified.get("publishedAt"));
        assertEquals(published.deepCopy().put("canEdit", false), api.getCard(outsider, id));
        assertEquals(Jdbc.json(published), Jdbc.json(
                node(api.listCards(actor, Map.of("publishedOnly", "true"))).at("/items/0")));
        assertEquals(1, node(api.listCards(actor, Map.of("status", "modified"))).path("total").asInt());
        assertEquals(1, node(api.listCards(outsider, Map.of("status", "published",
                "search", "包裹", "category", "order"))).path("total").asInt());
        for (var filter : List.of(Map.of("search", "尚未"), Map.of("category", "analytics"),
                Map.of("status", "modified")))
            assertEquals(0, node(api.listCards(outsider, filter)).path("total").asInt());
        for (var user : List.of(actor, outsider))
            assertEquals("包裹", catalog.attachedCard(user.principal(), id).at("/document/name").asText());
        assertEquals(404, assertThrows(ConfigurationStore.Failure.class,
                () -> api.saveCard(outsider, id, 3L, "overwrite", card("不可写", "order"))).status);
        assertEquals(404, assertThrows(ConfigurationStore.Failure.class,
                () -> api.publishCard(outsider, id, 3, "unowned")).status);
        assertEquals(404, assertThrows(ConfigurationStore.Failure.class,
                () -> api.deleteCard(outsider, id)).status);
        var copy = api.saveCard(outsider, null, null, "copy", api.getCard(outsider, id).get("document"));
        assertTrue(copy.path("canEdit").asBoolean());
        assertEquals("draft", copy.path("status").asText());
        assertNotEquals(draft.path("id"), copy.path("id"));
        api.publishCard(actor, id, 3, "publish-again");
        assertEquals("尚未发布", catalog.attachedCard(outsider.principal(), id).at("/document/name").asText());
        for (var wrong : List.of(
                new Accounts.Actor(actor.userId(), "different", actor.tenantId(), "admin", "admin", true, "", "", "", ""),
                new Accounts.Actor(actor.userId(), actor.spaceId(), "different", "admin", "admin", true, "", "", "", ""))) {
            assertTrue(node(api.listCards(wrong)).path("items").isEmpty());
            assertEquals(404, assertThrows(ConfigurationStore.Failure.class, () -> api.getCard(wrong, id)).status);
        }
        db.tx(c -> Jdbc.update(c, "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE user_id=?",
                outsider.userId()));
        assertTrue(node(api.listCards(outsider)).path("items").isEmpty());
        assertEquals(404, assertThrows(ConfigurationStore.Failure.class, () -> api.getCard(outsider, id)).status);
        api.deleteCard(actor, id);
        assertNull(catalog.attachedCard(actor.principal(), id));
    }

    @Test
    void prePublicationCardsStayPrivateAndOwnerAttachmentsUseTheirOriginalRevision() throws Exception {
        addMember();
        var legacy = JSON.createObjectNode().put("name", "旧版卡片").put("category", "order");
        legacy.set("document", card("旧版卡片", "order"));
        var old = db.tx(c -> resources.save(c, actor, A2uiCardsApi.GUIDE_KIND, null, legacy, null));
        String id = old.path("id").asText();
        var catalog = new ExecutionResources(resources);
        assertEquals("draft", api.getCard(actor, id).path("status").asText());
        assertTrue(node(api.listCards(actor, Map.of("publishedOnly", "true"))).path("items").isEmpty());
        for (int i = 1; i <= 2; i++) {
            assertNull(catalog.attachedCard(outsider.principal(), id));
            assertEquals("旧版卡片", catalog.attachedCard(actor.principal(), id).at("/document/name").asText());
            api.saveCard(actor, id, (long) i, "edit-" + i, card("新内容" + i, "order"));
        }
        assertTrue(node(api.listCards(outsider)).path("items").isEmpty());
        assertEquals("旧版卡片", catalog.attachedCard(actor.principal(), id).at("/document/name").asText());
        api.publishCard(actor, id, 3L, "legacy-release");
        assertEquals("新内容2", catalog.attachedCard(outsider.principal(), id).at("/document/name").asText());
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

        api.publishCard(actor, guide.path("id").asText(), 1, "guide-release");
        var compiled = new DefinitionCompiler(catalog, resources).compile(actor.principal(), saved);
        String system = compiled.path("system").asText();
        assertTrue(system.contains("[空间允许的组件白名单（仅可使用以下组件）]\nCard, Column, Row, Text, Button"));
        assertTrue(system.contains("[已挂载的业务卡片参考范例（Few-Shot）]"));
        assertTrue(system.contains("订单详情动态卡"));
        assertTrue(system.contains("当查单工具返回订单信息时参考此卡片"));
        assertTrue(system.contains("studioCard"));
        assertTrue(system.contains("leftPercent"));
        assertTrue(system.contains("#2563eb"));
        assertTrue(system.contains("studioCard.visual"));
        assertTrue(system.contains("updateDataModel.value.studioVisual"));
        assertTrue(system.contains("activeStep"));
        assertTrue(system.contains("captions"));
    }
}
