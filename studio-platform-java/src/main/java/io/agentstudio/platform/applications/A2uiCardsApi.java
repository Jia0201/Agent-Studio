package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.execution.BuilderRunRecords;
import io.agentstudio.platform.execution.BuiltinAgent;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationSecrets;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.A2uiCardDirectory;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Workspace-scoped A2UI theme/catalog settings, reusable Few-Shot business card guides,
 * and the private card design agent.
 */
public final class A2uiCardsApi {
    public static final String SETTINGS_KIND = "a2ui-settings";
    public static final String GUIDE_KIND = A2uiCardDirectory.KIND;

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
    public static final Set<String> CATEGORIES = A2uiCardDirectory.CATEGORIES;

    private static final Pattern HEX_COLOR = Pattern.compile("^#[0-9a-fA-F]{6}$");

    final Resources resources;
    private final CardDesignGateway designer;

    record DesignTurn(String key, String conversationId) {}

    @FunctionalInterface
    interface CardDesignGateway {
        String generate(Accounts.Actor actor, String deployment, String prompt, String context,
                DesignTurn turn, ObjectNode evidence)
                throws Exception;
    }

    public A2uiCardsApi(Resources resources, ExecutionLinks execution, boolean sandboxRequired) {
        this(resources, (actor, deployment, prompt, context, turn, evidence) -> {
            if (sandboxRequired && (execution == null || !execution.isolatedSessions()))
                throw fail(503, "BUILDER_SESSION_SANDBOX_UNAVAILABLE");
            if (execution == null) throw fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
            // BuilderRuntime checks the gateway and resolves the actor's available chat model once.
            var records = BuilderRunRecords.forCard(null).conversation(turn.conversationId());
            var result = execution.builderRuntime(resources)
                    .generateCard(actor, deployment, prompt, context, turn.key(), records);
            records.validated(evidence);
            return result.text();
        });
    }

    A2uiCardsApi(Resources resources, CardDesignGateway designer) {
        this.resources = Objects.requireNonNull(resources);
        this.designer = Objects.requireNonNull(designer);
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
            if (method.equals("GET")) return HttpApi.ok(listCards(a, HttpApi.query(x.getRequestURI().getRawQuery())));
            if (method.equals("POST")) return new HttpApi.Result(201, saveCard(a, null, null, key, HttpApi.body(x)));
        }
        if (path.equals("/studio/a2ui/cards/generate")) {
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            if (!method.equals("GET") && !method.equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
            if (x.getRequestURI().getRawQuery() != null) throw fail(400, "INVALID_QUERY");
            var keys = x.getRequestHeaders().get("Idempotency-Key");
            if (keys == null || keys.size() != 1) throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
            if (method.equals("GET"))
                return HttpApi.ok(new A2uiGenerationReceipt(resources, a, key).read());
            return HttpApi.ok(generateCard(a, key, HttpApi.body(x)));
        }
        if (path.startsWith("/studio/a2ui/cards/")) {
            String[] p = path.split("/");
            if (p.length == 6 && p[5].equals("publish")) {
                if (!method.equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
                if (x.getRequestURI().getRawQuery() != null) throw fail(400, "INVALID_QUERY");
                var headers = x.getRequestHeaders();
                if (headers.getOrDefault("Idempotency-Key", List.of()).size() != 1)
                    throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
                if (headers.getOrDefault("If-Match", List.of()).size() != 1)
                    throw fail(400, "EXPECTED_REVISION_REQUIRED");
                if (x.getRequestBody().read() != -1) throw fail(400, "UNEXPECTED_BODY");
                return HttpApi.ok(publishCard(a, RequestFields.uuid(p[4]),
                        RequestFields.revision(headers.getFirst("If-Match")), key));
            }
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
        return validateCardGuide(input, null);
    }

    private ObjectNode validateCardGuide(JsonNode input, List<String> allowed) {
        if (input == null || !input.isObject()) throw fail(400, "INVALID_A2UI_CARD_GUIDE");
        fields(input, "name", "category", "description", "sampleData", "a2uiJsonl");
        String name = required(input, "name", 64);
        String category = input.path("category").asText("general").trim();
        if (!CATEGORIES.contains(category)) throw fail(400, "INVALID_CARD_CATEGORY");
        String description = required(input, "description", 500);
        String a2uiJsonl = required(input, "a2uiJsonl", 65536);

        A2uiCardDesigner.validateGuide(a2uiJsonl, allowed);

        JsonNode sampleData = input.path("sampleData");
        if (sampleData.isMissingNode() || sampleData.isNull()) {
            sampleData = ConfigurationStore.JSON.createObjectNode();
        } else if (!sampleData.isObject()) {
            throw fail(400, "INVALID_SAMPLE_DATA");
        }
        ConfigurationSecrets.check(sampleData);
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

    public Map<String, Object> listCards(Accounts.Actor a) throws Exception {
        return listCards(a, Map.of());
    }

    public Map<String, Object> listCards(Accounts.Actor a, Map<String, String> query) throws Exception {
        return A2uiCardDirectory.list(resources, a, query);
    }

    public ObjectNode getCard(Accounts.Actor a, String id) throws Exception {
        return A2uiCardDirectory.get(resources, a, id);
    }

    private static ObjectNode cardBody(ObjectNode document) {
        var body = ConfigurationStore.JSON.createObjectNode();
        for (String field : List.of("name", "description", "category"))
            body.put(field, document.get(field).asText());
        body.set("document", document);
        return body;
    }

    private static ObjectNode draftPublication(JsonNode previous) {
        var publication = ConfigurationStore.JSON.createObjectNode().put("version", 0);
        if (previous == null) return publication;
        long revision = previous.path("revision").asLong();
        // An old private example may already be attached. Preserve just that historical
        // revision for its owner, never as a workspace publication.
        if (!previous.has("publication")) return publication.put("legacyRevision", revision);
        if (previous.at("/publication/version").asLong() == revision) {
            return publication.put("version", revision)
                    .put("versionId", previous.path("versionId").asText())
                    .put("updatedAt", previous.path("updatedAt").asText());
        }
        return (ObjectNode) previous.get("publication").deepCopy();
    }

    public ObjectNode saveCard(
            Accounts.Actor a, String id, Long revision, String key, JsonNode input)
            throws Exception {
        var doc = validateCardGuide(input, allowedComponents(getSettings(a).path("settings")));
        if (id != null && (revision == null || revision < 1))
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        var request = node(Map.of("expectedRevision", revision == null ? 0L : revision, "document", doc));
        return once(a, "save:" + Objects.toString(id, "new"), key, request, c -> {
            var previous = id == null ? null : resources.get(c, a, GUIDE_KIND, id, null, true);
            var body = cardBody(doc);
            body.set("publication", draftPublication(previous));
            return A2uiCardDirectory.record(resources.save(c, a, GUIDE_KIND, id, body, revision), true);
        });
    }

    public ObjectNode publishCard(Accounts.Actor a, String id, long revision, String key)
            throws Exception {
        RequestFields.requestKey(key);
        if (revision < 1) throw fail(400, "EXPECTED_REVISION_REQUIRED");
        return once(a, "publish:" + id, key, node(Map.of("expectedRevision", revision)), c -> {
            var current = resources.get(c, a, GUIDE_KIND, id, null, true);
            if (current.path("revision").asLong() != revision)
                throw fail(409, "RESOURCE_VERSION_CONFLICT");
            if (current.at("/publication/version").asLong() == revision)
                return A2uiCardDirectory.record(current, true);
            var doc = validateCardGuide(current.path("document"), currentComponents(c, a));
            var body = cardBody(doc);
            body.putObject("publication").put("version", revision + 1);
            var published = resources.save(c, a, GUIDE_KIND, id, body, revision);
            audit(c, a, "a2ui.card.published", id);
            return A2uiCardDirectory.record(published, true);
        });
    }

    private List<String> currentComponents(Connection c, Accounts.Actor a) throws Exception {
        var row = one(c, """
                SELECT id FROM studio_res_item_view WHERE kind=? AND tenant_id=? AND space_id=?
                AND owner_id=? AND deleted=FALSE ORDER BY created_at,id LIMIT 1 FOR UPDATE
                """, SETTINGS_KIND, a.tenantId(), a.spaceId(), a.userId());
        if (row == null) return ALL_BASIC_COMPONENTS;
        return allowedComponents(resources.get(c, a, SETTINGS_KIND, text(row, "id"), null, true)
                .path("settings"));
    }

    private ObjectNode once(Accounts.Actor a, String operation, String key, JsonNode request,
            Jdbc.Work<ObjectNode> work) throws Exception {
        if (key == null || key.isBlank()) return resources.db.tx(work);
        RequestFields.requestKey(key);
        String scope = Passwords.digest(a.tenantId() + ":" + a.spaceId() + ":a2ui-card-" + operation);
        String digest = Passwords.digest(json(request));
        return resources.db.tx(c -> {
            resources.writeContext(c, a);
            var prior = one(c, """
                    SELECT digest,response_json FROM studio_biz_request_view
                    WHERE actor_id=? AND scope_id=? AND request_key=? FOR UPDATE
                    """, a.userId(), scope, key);
            if (prior != null) {
                if (!text(prior, "digest").equals(digest)) throw fail(409, "IDEMPOTENCY_CONFLICT");
                var saved = (ObjectNode) ConfigurationStore.JSON.readTree(text(prior, "response_json"));
                return saved.has("status") ? saved : A2uiCardDirectory.record(saved, true);
            }
            var saved = work.run(c);
            update(c, """
                    INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                    VALUES (?,?,?,?,?)
                    """, a.userId(), scope, key, digest, document(c, json(saved)));
            return saved;
        });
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

    public static String systemPrompt() {
        return BuiltinAgent.CARD.catalog().compiledPrompt(A2uiCardDesigner.PROMPT);
    }

    static String runtimePrompt(List<String> allowed) {
        return systemPrompt() + "\n当前空间仅允许以下组件：" + String.join(", ", allowed);
    }

    static List<String> allowedComponents(JsonNode settings) {
        var allowed = new ArrayList<String>();
        for (var item : settings.path("allowedComponents")) {
            if (!ALL_BASIC_COMPONENTS.contains(item.asText())) throw fail(400, "UNKNOWN_A2UI_COMPONENT");
            allowed.add(item.asText());
        }
        if (!allowed.containsAll(REQUIRED_COMPONENTS)) throw fail(400, "CORE_A2UI_COMPONENTS_REQUIRED");
        return allowed;
    }

    public ObjectNode generateCard(Accounts.Actor a, String key, JsonNode input) throws Exception {
        var receipt = new A2uiGenerationReceipt(resources, a, key);
        var original = A2uiCardDesigner.validateRequest(input);
        return receipt.once(input, () -> {
            var settings = getSettings(a).path("settings");
            var allowed = allowedComponents(settings);
            String prompt = runtimePrompt(allowed);
            var evidence = ConfigurationStore.JSON.createObjectNode();
            var turn = new DesignTurn(RequestFields.versionId(a, "a2ui-design/" + key, input),
                    input.path("conversationId").textValue());
            var answer = designer.generate(a, input.path("deploymentId").asText(), prompt,
                    A2uiCardDesigner.context(input, settings), turn, evidence);
            var result = A2uiCardDesigner.answer(answer, original, input.path("design"), allowed);
            if (!evidence.path("agentSteps").isEmpty()) result.set("agentSteps", evidence.get("agentSteps"));
            return result;
        });
    }
}
