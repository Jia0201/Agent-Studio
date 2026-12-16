package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Workspace-scoped A2UI theme/catalog settings, reusable Few-Shot business card guides,
 * and real-model A2UI card generation.
 */
public final class A2uiCardsApi {
    public static final String SETTINGS_KIND = "a2ui-settings";
    public static final String GUIDE_KIND = "a2ui-card-guide";

    public static final List<String> ALL_BASIC_COMPONENTS =
            List.of(
                    "Card",
                    "Column",
                    "Row",
                    "List",
                    "Tabs",
                    "Modal",
                    "Divider",
                    "Text",
                    "Image",
                    "Icon",
                    "Video",
                    "AudioPlayer",
                    "Button",
                    "TextField",
                    "CheckBox",
                    "ChoicePicker",
                    "Slider",
                    "DateTimeInput");

    public static final Set<String> REQUIRED_COMPONENTS = Set.of("Card", "Column", "Row", "Text");
    public static final Set<String> CATEGORIES =
            Set.of("order", "approval", "analytics", "form", "general");

    private static final Pattern HEX_COLOR = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final Pattern FENCE_A2UI =
            Pattern.compile("(?is)```(?:a2ui|json)\\s*\\r?\\n([\\s\\S]*?)```");
    private static final Pattern UNSAFE_URL =
            Pattern.compile("(?i)(?:javascript|vbscript|data\\s*:\\s*text/html)\\s*:");
    private static final Set<String> FORBIDDEN_TOKENS =
            Set.of("__proto__", "prototype", "constructor");

    final Resources resources;
    final SkillBuilderModel model;

    public A2uiCardsApi(Resources resources, SkillBuilderModel model) {
        this.resources = Objects.requireNonNull(resources);
        this.model = model;
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor a) throws Exception {
        String path = x.getRequestURI().getPath().substring(4);
        String method = x.getRequestMethod();
        String key = x.getRequestHeaders().getFirst("Idempotency-Key");

        if (path.equals("/studio/a2ui/settings")) {
            if (method.equals("GET")) return HttpApi.ok(getSettings(a));
            if (method.equals("PUT")) {
                Long rev =
                        x.getRequestHeaders().getFirst("If-Match") == null
                                ? null
                                : RequestFields.revision(x.getRequestHeaders().getFirst("If-Match"));
                return HttpApi.ok(saveSettings(a, rev, key, HttpApi.body(x)));
            }
        }
        if (path.equals("/studio/a2ui/cards")) {
            if (method.equals("GET")) return HttpApi.ok(listCards(a));
            if (method.equals("POST")) return new HttpApi.Result(201, saveCard(a, null, null, key, HttpApi.body(x)));
        }
        if (path.equals("/studio/a2ui/cards/generate") && method.equals("POST")) {
            return HttpApi.ok(generateCard(a, key, HttpApi.body(x)));
        }
        if (path.startsWith("/studio/a2ui/cards/")) {
            String[] p = path.split("/");
            if (p.length == 5) {
                String id = RequestFields.uuid(p[4]);
                if (method.equals("GET")) return HttpApi.ok(getCard(a, id));
                if (method.equals("PATCH")) {
                    return HttpApi.ok(
                            saveCard(
                                    a,
                                    id,
                                    RequestFields.revision(
                                            x.getRequestHeaders().getFirst("If-Match")),
                                    key,
                                    HttpApi.body(x)));
                }
                if (method.equals("DELETE")) {
                    return HttpApi.ok(deleteCard(a, id));
                }
            }
        }
        return null;
    }

    public static ObjectNode defaultSettings() {
        var out = ConfigurationStore.JSON.createObjectNode();
        out.put("primaryColor", "#2563eb");
        out.put("borderRadius", "md");
        out.put("density", "comfortable");
        ArrayNode comps = out.putArray("allowedComponents");
        for (String name : ALL_BASIC_COMPONENTS) comps.add(name);
        return out;
    }

    public ObjectNode getSettings(Accounts.Actor a) throws Exception {
        var items = resources.list(a, SETTINGS_KIND);
        var out = ConfigurationStore.JSON.createObjectNode();
        if (items.isEmpty()) {
            out.put("revision", 0);
            out.set("settings", defaultSettings());
            out.putNull("updatedAt");
            return out;
        }
        var current = items.get(0);
        out.put("id", current.path("id").asText());
        out.put("revision", current.path("revision").asLong());
        out.set(
                "settings",
                current.path("settings").isObject()
                        ? current.path("settings").deepCopy()
                        : defaultSettings());
        out.put(
                "updatedAt",
                current.path("updatedAt").asText(current.path("createdAt").asText()));
        return out;
    }

    public ObjectNode validateSettings(JsonNode input) {
        if (input == null || !input.isObject()) throw fail(400, "INVALID_A2UI_SETTINGS");
        fields(input, "primaryColor", "borderRadius", "density", "allowedComponents");
        String primaryColor = input.path("primaryColor").asText("#2563eb").trim();
        if (!HEX_COLOR.matcher(primaryColor).matches()) throw fail(400, "INVALID_PRIMARY_COLOR");
        String borderRadius = input.path("borderRadius").asText("md").trim();
        if (!Set.of("sm", "md", "lg").contains(borderRadius))
            throw fail(400, "INVALID_BORDER_RADIUS");
        String density = input.path("density").asText("comfortable").trim();
        if (!Set.of("comfortable", "compact").contains(density))
            throw fail(400, "INVALID_DENSITY");

        var allowedNode = input.path("allowedComponents");
        List<String> allowed = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (allowedNode.isMissingNode()) {
            allowed.addAll(ALL_BASIC_COMPONENTS);
        } else {
            if (!allowedNode.isArray() || allowedNode.isEmpty())
                throw fail(400, "INVALID_ALLOWED_COMPONENTS");
            for (var item : allowedNode) {
                if (!item.isTextual()) throw fail(400, "INVALID_ALLOWED_COMPONENTS");
                String name = item.asText().trim();
                if (!ALL_BASIC_COMPONENTS.contains(name))
                    throw fail(400, "UNKNOWN_A2UI_COMPONENT");
                if (seen.add(name)) allowed.add(name);
            }
        }
        if (!seen.isEmpty() && !seen.containsAll(REQUIRED_COMPONENTS)) {
            throw fail(400, "CORE_A2UI_COMPONENTS_REQUIRED");
        }
        var clean = ConfigurationStore.JSON.createObjectNode();
        clean.put("primaryColor", primaryColor);
        clean.put("borderRadius", borderRadius);
        clean.put("density", density);
        ArrayNode arr = clean.putArray("allowedComponents");
        for (String name : allowed) arr.add(name);
        return clean;
    }

    public ObjectNode saveSettings(Accounts.Actor a, Long expectedRevision, String key, JsonNode input)
            throws Exception {
        var clean = validateSettings(input);
        return resources.db.tx(
                c -> {
                    var existing =
                            one(
                                    c,
                                    "SELECT id,revision FROM studio_res_item_view WHERE kind=?"
                                            + " AND tenant_id=? AND space_id=? AND owner_id=?"
                                            + " AND deleted=FALSE ORDER BY created_at,id LIMIT 1",
                                    SETTINGS_KIND,
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId());
                    String id = existing == null ? null : text(existing, "id");
                    Long rev =
                            id == null
                                    ? null
                                    : (expectedRevision != null
                                            ? expectedRevision
                                            : number(existing, "revision"));
                    var body = ConfigurationStore.JSON.createObjectNode();
                    body.put("name", "A2UI Workspace Settings");
                    body.set("settings", clean);
                    var saved = resources.save(c, a, SETTINGS_KIND, id, body, rev);
                    var out = ConfigurationStore.JSON.createObjectNode();
                    out.put("id", saved.path("id").asText());
                    out.put("revision", saved.path("revision").asLong());
                    out.set("settings", saved.path("settings").deepCopy());
                    out.put(
                            "updatedAt",
                            saved.path("updatedAt").asText(saved.path("createdAt").asText()));
                    return out;
                });
    }

    public ObjectNode validateCardGuide(JsonNode input) {
        if (input == null || !input.isObject()) throw fail(400, "INVALID_A2UI_CARD_GUIDE");
        fields(input, "name", "category", "description", "sampleData", "a2uiJsonl");
        String name = required(input, "name", 64);
        String category = input.path("category").asText("general").trim();
        if (!CATEGORIES.contains(category)) throw fail(400, "INVALID_CARD_CATEGORY");
        String description = required(input, "description", 500);
        String a2uiJsonl = required(input, "a2uiJsonl", 65536);

        if (UNSAFE_URL.matcher(a2uiJsonl).find()) throw fail(400, "UNSAFE_A2UI_URL");
        validateA2uiJsonlSafety(a2uiJsonl);

        JsonNode sampleData = input.path("sampleData");
        if (sampleData.isMissingNode() || sampleData.isNull()) {
            sampleData = ConfigurationStore.JSON.createObjectNode();
        } else if (!sampleData.isObject()) {
            throw fail(400, "INVALID_SAMPLE_DATA");
        }
        try {
            if (ConfigurationStore.JSON
                            .writeValueAsString(sampleData)
                            .getBytes(StandardCharsets.UTF_8)
                            .length
                    > 32768) {
                throw fail(400, "SAMPLE_DATA_TOO_LARGE");
            }
        } catch (ConfigurationStore.Failure e) {
            throw e;
        } catch (Exception e) {
            throw fail(400, "INVALID_SAMPLE_DATA");
        }

        var doc = ConfigurationStore.JSON.createObjectNode();
        doc.put("name", name);
        doc.put("category", category);
        doc.put("description", description);
        doc.set("sampleData", sampleData.deepCopy());
        doc.put("a2uiJsonl", a2uiJsonl);
        return doc;
    }

    private static void validateA2uiJsonlSafety(String raw) {
        int validLines = 0;
        String trimmed = raw.trim();
        // Accept JSON array or JSONL
        try {
            JsonNode parsed = ConfigurationStore.JSON.readTree(trimmed);
            if (parsed != null && parsed.isArray()) {
                for (JsonNode node : parsed) {
                    checkNodeSafe(node);
                    validLines++;
                }
                if (validLines == 0) throw fail(400, "INVALID_A2UI_JSONL");
                return;
            }
            if (parsed != null && parsed.isObject()) {
                checkNodeSafe(parsed);
                return;
            }
        } catch (ConfigurationStore.Failure e) {
            throw e;
        } catch (Exception ignored) {
            // Fall through to JSONL line-by-line check
        }
        for (String line : trimmed.split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty()) continue;
            try {
                JsonNode node = ConfigurationStore.JSON.readTree(s);
                if (node == null || !node.isObject()) throw fail(400, "INVALID_A2UI_JSONL");
                checkNodeSafe(node);
                validLines++;
            } catch (ConfigurationStore.Failure e) {
                throw e;
            } catch (Exception e) {
                throw fail(400, "INVALID_A2UI_JSONL");
            }
        }
        if (validLines == 0) throw fail(400, "INVALID_A2UI_JSONL");
    }

    private static void checkNodeSafe(JsonNode node) {
        if (node == null) return;
        if (node.isObject()) {
            var it = node.fields();
            while (it.hasNext()) {
                var entry = it.next();
                String key = entry.getKey();
                if (FORBIDDEN_TOKENS.contains(key)) throw fail(400, "UNSAFE_A2UI_PATH");
                JsonNode val = entry.getValue();
                if ((key.equals("path") || key.equals("@path")) && val.isTextual()) {
                    for (String seg : val.asText().split("/")) {
                        if (FORBIDDEN_TOKENS.contains(seg)) throw fail(400, "UNSAFE_A2UI_PATH");
                    }
                }
                if ((key.equals("url") || key.equals("href"))
                        && val.isTextual()
                        && UNSAFE_URL.matcher(val.asText()).find()) {
                    throw fail(400, "UNSAFE_A2UI_URL");
                }
                checkNodeSafe(val);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) checkNodeSafe(child);
        }
    }

    private static ObjectNode cardRecord(JsonNode resource) {
        var out = ConfigurationStore.JSON.createObjectNode();
        out.put("id", resource.path("id").asText());
        out.put("revision", resource.path("revision").asLong());
        out.put("versionId", resource.path("versionId").asText());
        out.set("document", resource.path("document").deepCopy());
        out.put("createdAt", resource.path("createdAt").asText());
        out.put("updatedAt", resource.path("updatedAt").asText(resource.path("createdAt").asText()));
        return out;
    }

    public Map<String, Object> listCards(Accounts.Actor a) throws Exception {
        var items = new ArrayList<JsonNode>();
        for (var value : resources.list(a, GUIDE_KIND)) items.add(cardRecord(value));
        return Map.of("items", items);
    }

    public ObjectNode getCard(Accounts.Actor a, String id) throws Exception {
        return cardRecord(resources.get(a, GUIDE_KIND, id));
    }

    public ObjectNode saveCard(
            Accounts.Actor a, String id, Long revision, String key, JsonNode input)
            throws Exception {
        var doc = validateCardGuide(input);
        if (id != null && (revision == null || revision < 1))
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        var body = ConfigurationStore.JSON.createObjectNode();
        body.put("name", doc.path("name").asText());
        body.put("description", doc.path("description").asText());
        body.put("category", doc.path("category").asText());
        body.set("document", doc);
        if (key != null && !key.isBlank()) {
            RequestFields.requestKey(key);
            String scopeKey =
                    Passwords.digest(
                            a.tenantId()
                                    + ":"
                                    + a.spaceId()
                                    + ":a2ui-card-save:"
                                    + Objects.toString(id, "new"));
            String digest =
                    Passwords.digest(
                            json(
                                    node(
                                            Map.of(
                                                    "expectedRevision",
                                                    revision == null ? 0L : revision,
                                                    "document",
                                                    doc))));
            return (ObjectNode)
                    resources.db.tx(
                            c -> {
                                resources.writeContext(c, a);
                                var prev =
                                        one(
                                                c,
                                                "SELECT digest,response_json FROM"
                                                        + " studio_biz_request_view WHERE"
                                                        + " actor_id=? AND scope_id=? AND"
                                                        + " request_key=?",
                                                a.userId(),
                                                scopeKey,
                                                key);
                                if (prev != null) {
                                    if (!text(prev, "digest").equals(digest))
                                        throw fail(409, "IDEMPOTENCY_CONFLICT");
                                    return ConfigurationStore.JSON.readTree(
                                            text(prev, "response_json"));
                                }
                                var saved =
                                        cardRecord(
                                                resources.save(
                                                        c, a, GUIDE_KIND, id, body, revision));
                                update(
                                        c,
                                        "INSERT INTO studio_biz_request_view"
                                                + " (actor_id,scope_id,request_key,digest,response_json)"
                                                + " VALUES (?,?,?,?,?)",
                                        a.userId(),
                                        scopeKey,
                                        key,
                                        digest,
                                        document(c, json(saved)));
                                return saved;
                            });
        }
        return resources.db.tx(
                c -> cardRecord(resources.save(c, a, GUIDE_KIND, id, body, revision)));
    }

    public Map<String, Object> deleteCard(Accounts.Actor a, String id) throws Exception {
        resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    resources.get(c, a, GUIDE_KIND, id, null, true);
                    update(c, "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?", id);
                    return null;
                });
        return Map.of("deleted", true, "id", id);
    }

    public ObjectNode generateCard(Accounts.Actor a, String key, JsonNode input) throws Exception {
        if (model == null) throw fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
        if (input == null || !input.isObject()) throw fail(400, "INVALID_GENERATE_REQUEST");
        fields(input, "deploymentId", "name", "category", "scenario", "sampleData");
        String deploymentId = RequestFields.uuid(required(input, "deploymentId", 64));
        String scenario = required(input, "scenario", 1500);
        JsonNode sampleData = input.path("sampleData");
        if (!sampleData.isObject()) throw fail(400, "SAMPLE_DATA_OBJECT_REQUIRED");
        String sampleJson = ConfigurationStore.JSON.writeValueAsString(sampleData);
        if (sampleJson.getBytes(StandardCharsets.UTF_8).length > 32768)
            throw fail(400, "SAMPLE_DATA_TOO_LARGE");

        String requestKey =
                (key != null && key.matches("[A-Za-z0-9._:-]{1,120}"))
                        ? key
                        : "a2ui-gen-" + UUID.randomUUID();

        var settings = getSettings(a).path("settings");
        List<String> allowed = new ArrayList<>();
        for (var c : settings.path("allowedComponents")) allowed.add(c.asText());
        if (allowed.isEmpty()) allowed.addAll(ALL_BASIC_COMPONENTS);

        String prompt =
                """
                你是 Agent Studio 的 A2UI v1.0 动态卡片架构师。
                请根据用户提供的「业务场景描述」和「真实业务 JSON 样例」，输出一份可直接被官方 @a2ui/react 渲染的 A2UI v1.0 JSONL。

                严格要求：
                1. 只输出一个 ```a2ui 代码块，代码块内为 JSONL（每行一条严格合法的 JSON），不要输出多余解释。
                2. 必须包含且仅包含以下 3 条消息：
                   - 第 1 行：{"version":"1.0","createSurface":{"surfaceId":"card-preview","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json"}}
                   - 第 2 行：{"version":"1.0","updateComponents":{"surfaceId":"card-preview","components":[...]}}
                   - 第 3 行：{"version":"1.0","updateDataModel":{"surfaceId":"card-preview","path":"/","value":{...}}}
                3. 组件必须包含 id="root" 的根组件（推荐 Card 包裹 Column），组件扁平平铺，通过 id 引用子节点。
                4. 仅允许使用当前空间白名单内的官方组件：%s
                5. Text 的 variant 仅支持 "body" 或 "caption"；Button 的 variant 仅支持 "primary"、"default"、"borderless"，且 Button 必须包含 child（指向一个 Text 组件 id）和 action: {"event":{"name":"...","userMessage":"...","context":{...}}}。
                6. 业务数据通过 {"@path":"/字段"} 绑定到第 3 行的 updateDataModel，严禁编造样例中不存在的敏感信息。
                """
                        .formatted(String.join(", ", allowed));

        String userContext =
                "卡片名称："
                        + input.path("name").asText("业务动态卡片")
                        + "\n业务场景与交互需求：\n"
                        + scenario
                        + "\n\n业务接口返回的 JSON 样例：\n"
                        + sampleJson;

        String rawText = model.generate(a, deploymentId, prompt, userContext, requestKey);
        String extracted = extractA2uiJsonl(rawText);
        if (extracted.isBlank()) throw fail(422, "MODEL_DID_NOT_RETURN_VALID_A2UI");
        validateA2uiJsonlSafety(extracted);

        var out = ConfigurationStore.JSON.createObjectNode();
        out.put("a2uiJsonl", extracted);
        out.put("rawText", rawText == null ? "" : rawText);
        ArrayNode allowedOut = out.putArray("allowedComponents");
        for (String name : allowed) allowedOut.add(name);
        return out;
    }

    static String extractA2uiJsonl(String text) {
        if (text == null || text.isBlank()) return "";
        Matcher matcher = FENCE_A2UI.matcher(text);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return trimmed;
        }
        return "";
    }
}
