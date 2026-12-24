package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;

/** Hydrates pinned image attachments into provider payloads and redacts base64 evidence. */
final class ModelAssetHydrator {
    private ModelAssetHydrator() {}

    static JsonNode hydrate(ModelAssets assets, Accounts.Actor a, JsonNode snapshot)
            throws Exception {
        var out = (ObjectNode) snapshot.deepCopy();
        String adapter = out.at("/endpoint/adapter").asText();
        var loaded = new HashMap<String, ModelAssets.Opened>();
        long total = 0;
        for (var m : out.path("messages")) {
            var pins = m.path("assetPins");
            if (pins.isEmpty()) continue;
            if (!out.path("capabilities").path("vision").asBoolean())
                throw fail(400, "MODEL_VISION_UNSUPPORTED");
            var content = ConfigurationStore.JSON.createArrayNode();
            content.addObject()
                    .put("type", adapter.equals("openai-responses") ? "input_text" : "text")
                    .put("text", m.path("content").asText());
            for (var pin : pins) {
                String key = pin.path("id").asText() + ":" + pin.path("revision").asLong();
                var image = loaded.get(key);
                if (image == null) {
                    image = assets.openPin(a, pin);
                    loaded.put(key, image);
                    total += image.bytes().length;
                    if (total > 32 * 1024 * 1024) throw fail(413, "MODEL_INPUT_ASSET_LIMIT");
                }
                String mime = image.metadata().path("mime").asText();
                if (!mime.startsWith("image/")) throw fail(400, "MODEL_CHAT_IMAGE_REQUIRED");
                String encoded = Base64.getEncoder().encodeToString(image.bytes());
                var block = content.addObject();
                if (adapter.equals("anthropic")) {
                    block.put("type", "image")
                            .putObject("source")
                            .put("type", "base64")
                            .put("media_type", mime)
                            .put("data", encoded);
                } else if (adapter.equals("openai-responses"))
                    block.put("type", "input_image")
                            .put("image_url", "data:" + mime + ";base64," + encoded);
                else
                    block.put("type", "image_url")
                            .putObject("image_url")
                            .put("url", "data:" + mime + ";base64," + encoded);
            }
            ((ObjectNode) m).set("content", content);
            ((ObjectNode) m).remove("assetPins");
        }
        for (var m : out.path("messages")) ((ObjectNode) m).remove("assetPins");
        return out;
    }

    static JsonNode evidence(JsonNode request) {
        var copy = request.deepCopy();
        redact(copy);
        return copy;
    }

    private static void redact(JsonNode value) {
        if (value.isObject()) {
            var object = (ObjectNode) value;
            var keys = new ArrayList<String>();
            value.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) {
                var child = value.get(key);
                if (child.isTextual()
                        && (child.asText().startsWith("data:image/")
                                || key.equals("data")
                                        && value.path("type").asText().equals("base64"))) {
                    object.put(key, "[image bytes omitted from request evidence]");
                } else redact(child);
            }
        } else if (value.isArray()) value.forEach(ModelAssetHydrator::redact);
    }
}
