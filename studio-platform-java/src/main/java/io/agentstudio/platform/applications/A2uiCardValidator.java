package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;

import io.agentstudio.contracts.ContractValidator;

import java.util.*;
import java.util.regex.Pattern;

/** Validates complete card documents. Unlike the streaming reader, never skips a broken line. */
public final class A2uiCardValidator {
    private static final ContractValidator DESIGN =
            new ContractValidator("a2ui-card-generation.v1.schema.json", "design");
    private static final ContractValidator DIALOGUE =
            new ContractValidator("a2ui-card-generation.v1.schema.json", "dialogue");
    private static final ObjectReader STRICT =
            JSON.readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final List<String> OPERATIONS =
            List.of("createSurface", "updateComponents", "updateDataModel");
    private static final Map<String, Set<String>> GENERATED_FIELDS =
            Map.of(
                    "createSurface", Set.of("surfaceId", "catalogId", "metadata", "sendDataModel"),
                    "updateComponents", Set.of("surfaceId", "components"),
                    "updateDataModel", Set.of("surfaceId", "path", "value"));
    private static final String BASIC =
            "https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json";
    private static final String LEGACY = BASIC.replace("v1_0", "v0_9");
    private static final Set<String> ALIASES = Set.of("basic", "basic_catalog", "standard");
    private static final Set<String> FORBIDDEN = Set.of("__proto__", "prototype", "constructor");
    private static final Pattern ID = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern UNSAFE =
            Pattern.compile("(?i)(?:javascript|vbscript)\\s*:|data\\s*:\\s*text/html");
    private static final Set<String> URL_FIELDS = Set.of("url", "href", "posterUrl", "iconUrl");
    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:");
    private static final int MAX_DEPTH = 32;
    private static final int MAX_COMPONENTS = 120;
    private static final String INVALID = "INVALID_A2UI_JSONL";
    private static final String COMPONENT = "INVALID_A2UI_COMPONENT";
    private static final String REFERENCE = "INVALID_A2UI_REFERENCE";

    private A2uiCardValidator() {}

    /**
     * A generated draft must be one ordered v1 Basic surface. Manual guides also support inline
     * components, multiple updates, catalog aliases, and existing v0.9 cards. A null allowlist
     * disables only workspace filtering, never Basic catalog validation.
     */
    public static List<JsonNode> validate(
            String raw, Collection<String> allowed, boolean generated) {
        List<JsonNode> messages = parse(raw);
        if (messages.isEmpty() || (generated && messages.size() != OPERATIONS.size()))
            throw fail(400, INVALID);
        Map<String, Surface> surfaces = new HashMap<>();
        for (int i = 0; i < messages.size(); i++) {
            JsonNode message = messages.get(i);
            inspect("", message, 0);
            if (generated && message.findValue("referenceBrief") != null)
                throw fail(400, INVALID);
            String op =
                    OPERATIONS.stream()
                            .filter(message::has)
                            .findFirst()
                            .orElseThrow(() -> fail(400, INVALID));
            JsonNode body = message.path(op);
            if (!body.isObject() || message.size() != (message.has("version") ? 2 : 1))
                throw fail(400, INVALID);
            String version = message.has("version") ? text(message.get("version"), INVALID) : "1.0";
            if (generated) {
                if (!op.equals(OPERATIONS.get(i))
                        || !"1.0".equals(message.path("version").textValue()))
                    throw fail(400, INVALID);
                var fields = body.fieldNames();
                while (fields.hasNext()) {
                    if (!GENERATED_FIELDS.get(op).contains(fields.next())) throw fail(400, INVALID);
                }
            }
            String catalog =
                    switch (version) {
                        case "1.0", "v1.0" -> BASIC;
                        case "0.9", "v0.9", "v0.9.1" -> LEGACY;
                        default -> throw fail(400, INVALID);
                    };
            String id = text(body.path("surfaceId"), INVALID);
            Surface surface = surfaces.get(id);
            switch (op) {
                case "createSurface" -> {
                    if (surface != null || surfaces.size() >= 8) throw fail(400, INVALID);
                    String supplied =
                            body.has("catalogId") ? text(body.get("catalogId"), INVALID) : "basic";
                    if (!catalog.equals(supplied) && (generated || !ALIASES.contains(supplied)))
                        throw fail(400, INVALID);
                    if ((body.has("sendDataModel") && !body.get("sendDataModel").isBoolean())
                            || (body.has("dataModel") && !body.get("dataModel").isObject()))
                        throw fail(400, INVALID);
                    surface = new Surface(catalog, body.at("/metadata/extensions/studioCard"));
                    surfaces.put(id, surface);
                    if (body.has("components"))
                        surface.add(body.get("components"), allowed, generated);
                }
                case "updateComponents", "updateDataModel" -> {
                    if (surface == null || !surface.catalog.equals(catalog))
                        throw fail(400, INVALID);
                    if (op.equals("updateComponents")) {
                        surface.add(body.path("components"), allowed, generated);
                    } else if (generated
                            && (!"/".equals(body.path("path").textValue())
                                    || !body.path("value").isObject())) {
                        throw fail(400, INVALID);
                    }
                }
            }
        }
        for (var surface : surfaces.values()) surface.checkReferences(generated);
        return messages;
    }

    // The wire schema checks value types and limits. Resolve style targets only after all
    // component updates have arrived, and always within the surface that owns the styles.
    static void validateDesign(JsonNode design, Set<String> ids) {
        if (design.isMissingNode()) return;
        if (!DESIGN.valid(design)) throw fail(400, "INVALID_A2UI_DESIGN");
        var targets = design.path("styles").fieldNames();
        while (targets.hasNext()) {
            String target = targets.next();
            if (FORBIDDEN.contains(target) || target.length() > 64 || !ID.matcher(target).matches()
                    || !target.equals("hero") && !ids.contains(target))
                throw fail(400, "INVALID_A2UI_DESIGN");
        }
    }

    static String dialogue(String raw) {
        try {
            JsonNode value = STRICT.readValue(raw);
            if (DIALOGUE.valid(value)) return value.get("reply").asText().strip();
        } catch (JsonProcessingException malformed) {
            throw fail(422, "MODEL_DID_NOT_RETURN_VALID_A2UI");
        }
        throw fail(422, "MODEL_DID_NOT_RETURN_VALID_A2UI");
    }

    private static List<JsonNode> parse(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 65536) throw fail(400, INVALID);
        List<JsonNode> result = new ArrayList<>();
        try {
            JsonNode value = STRICT.readValue(raw);
            if (value.size() == 1 && value.path("messages").isArray())
                value = value.get("messages");
            if (value.isArray()) value.forEach(result::add);
            else result.add(value);
        } catch (JsonProcessingException notSingleDocument) {
            // JSONL is not a single JSON document. Each line must itself end at the first value.
            try {
                for (String line : raw.split("\\r?\\n")) {
                    if (!line.isBlank()) result.add(STRICT.readValue(line));
                }
            } catch (JsonProcessingException malformedLine) {
                throw fail(400, INVALID);
            }
        }
        return result;
    }

    private static void inspect(String key, JsonNode node, int depth) {
        if (depth > MAX_DEPTH || (node.isNumber() && !Double.isFinite(node.doubleValue())))
            throw fail(400, INVALID);
        if (FORBIDDEN.contains(key)) throw fail(400, "UNSAFE_A2UI_PATH");
        if (node.isArray()) {
            for (var child : node) inspect("", child, depth + 1);
        } else if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                inspect(field.getKey(), field.getValue(), depth + 1);
            }
        } else if (node.isTextual()) {
            if (key.equals("path") || key.equals("@path")) {
                for (String part : node.textValue().split("/")) {
                    if (FORBIDDEN.contains(part)) throw fail(400, "UNSAFE_A2UI_PATH");
                }
            }
            // Dynamic URL bindings can resolve to values under arbitrary data-model keys.
            String value = node.textValue().replace("\t", "").replace("\r", "").replace("\n", "");
            if (UNSAFE.matcher(value).find()) throw fail(400, "UNSAFE_A2UI_URL");
            if (URL_FIELDS.contains(key)) {
                String url = value.strip().toLowerCase(Locale.ROOT).replace('\\', '/');
                if (url.startsWith("//")
                        || (SCHEME.matcher(url).find()
                                && !url.startsWith("https://")
                                && !url.startsWith("http://")
                                && !url.startsWith("data:image/")
                                && !url.startsWith("data:audio/")
                                && !url.startsWith("data:video/")))
                    throw fail(400, "UNSAFE_A2UI_URL");
            }
        }
    }

    private static String text(JsonNode value, String code) {
        if (!value.isTextual() || value.textValue().isBlank()) throw fail(400, code);
        return value.textValue();
    }

    private static final class Surface {
        final String catalog;
        final JsonNode design;
        final Map<String, List<String>> edges = new HashMap<>();
        int count;

        Surface(String catalog, JsonNode design) {
            this.catalog = catalog;
            this.design = design;
        }

        void add(JsonNode components, Collection<String> allowed, boolean generated) {
            count += components.size();
            if (!components.isArray() || components.isEmpty() || count > MAX_COMPONENTS)
                throw fail(400, INVALID);
            Set<String> batch = new HashSet<>();
            for (var component : components) {
                String id = text(component.path("id"), COMPONENT);
                String type = text(component.path("component"), COMPONENT);
                if (!batch.add(id)
                        || FORBIDDEN.contains(id)
                        || (generated && !ID.matcher(id).matches())
                        || !A2uiCardsApi.ALL_BASIC_COMPONENTS.contains(type)
                        || (component.has("@catalogId")
                                && !catalog.equals(component.get("@catalogId").textValue())))
                    throw fail(400, COMPONENT);
                if (allowed != null && !allowed.contains(type))
                    throw fail(400, "A2UI_COMPONENT_NOT_ALLOWED");
            }
            for (var component : components) {
                String id = component.get("id").textValue();
                String type = component.get("component").textValue();
                if (component.has("weight")
                        && (!component.get("weight").isNumber()
                                || component.get("weight").doubleValue() < 0))
                    throw fail(400, COMPONENT);
                if (generated) checkGeneratedFields(type, component);
                edges.put(id, children(type, component));
            }
        }

        void checkReferences(boolean generated) {
            validateDesign(design, edges.keySet());
            Map<String, Integer> heights = new HashMap<>();
            Set<String> visiting = new HashSet<>();
            height("root", visiting, heights);
            if (generated && heights.size() != edges.size()) throw fail(400, REFERENCE);
            for (String id : edges.keySet()) height(id, visiting, heights);
        }

        // Check even disconnected nodes; memoize shared subtrees to avoid exponential traversal.
        int height(String id, Set<String> visiting, Map<String, Integer> heights) {
            Integer known = heights.get(id);
            if (known != null) return known;
            if (!edges.containsKey(id) || !visiting.add(id)) throw fail(400, REFERENCE);
            int height = 1;
            for (String child : edges.get(id)) {
                height = Math.max(height, 1 + height(child, visiting, heights));
                if (height > MAX_DEPTH) throw fail(400, REFERENCE);
            }
            visiting.remove(id);
            heights.put(id, height);
            return height;
        }
    }

    private static void checkGeneratedFields(String type, JsonNode node) {
        switch (type) {
            case "Text" -> {
                var value = node.path("text");
                if (!value.isTextual()
                        && !value.path("@path").isTextual()
                        && !value.path("path").isTextual()
                        && !value.path("@call").isTextual()
                        && !value.path("call").isTextual()) throw fail(400, COMPONENT);
                if (node.has("variant")
                        && !Set.of("body", "caption").contains(node.get("variant").asText()))
                    throw fail(400, COMPONENT);
            }
            case "Button" -> {
                text(node.at("/action/event/name"), COMPONENT);
                if (node.has("variant")
                        && !Set.of("primary", "default", "borderless")
                                .contains(node.get("variant").asText())) throw fail(400, COMPONENT);
            }
            case "Image", "Video", "AudioPlayer" -> require(node, "url");
            case "Icon" -> require(node, "name");
            case "CheckBox", "TextField" -> require(node, "label", "value");
            case "ChoicePicker" -> require(node, "options", "value");
            case "Slider" -> require(node, "max", "value");
            case "DateTimeInput" -> require(node, "value");
            case "Tabs" -> {
                for (var tab : node.path("tabs")) require(tab, "title");
            }
        }
    }

    private static void require(JsonNode node, String... fields) {
        for (String field : fields) {
            if (!node.hasNonNull(field)) throw fail(400, COMPONENT);
        }
    }

    private static List<String> children(String type, JsonNode node) {
        List<String> children = new ArrayList<>();
        switch (type) {
            case "Card", "Button" -> children.add(text(node.path("child"), REFERENCE));
            case "Column", "Row", "List" -> {
                var list = node.path("children");
                if (list.isArray()) {
                    for (var child : list) children.add(text(child, REFERENCE));
                } else {
                    text(list.path("path"), REFERENCE);
                    children.add(text(list.path("componentId"), REFERENCE));
                }
            }
            case "Tabs" -> {
                var tabs = node.path("tabs");
                if (!tabs.isArray() || tabs.isEmpty()) throw fail(400, REFERENCE);
                for (var tab : tabs) children.add(text(tab.path("child"), REFERENCE));
            }
            case "Modal" -> {
                children.add(text(node.path("trigger"), REFERENCE));
                children.add(text(node.path("content"), REFERENCE));
            }
        }
        return children;
    }
}
