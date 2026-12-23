package io.agentstudio.platform.parameters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Set;

/** The trial panel and /runs share this projection. Display hints are never request values. */
public final class PlaygroundParameters {
    private PlaygroundParameters() {}

    public static ArrayNode definitions(JsonNode model, String operation) {
        var definitions = ModelParameters.definitions(model, operation);
        String provider = "chat".equals(operation) ? CatalogChatParameters.provider(model) : "";
        String id = model.path("catalogModelId").asText("").toLowerCase(Locale.ROOT);
        for (var item : definitions) {
            var d = (ObjectNode) item;
            d.put("platformDefaultMode", "provider-default");
            d.remove("platformDefaultValue");
            if (!"supported".equals(d.path("support").asText())) continue;
            String key = d.path("key").asText();
            if (key.equals("tools")) {
                d.put("support", "unsupported");
                continue;
            }
            switch (provider) {
                case "qwen" -> qwen(id, key, d);
                case "deepseek" -> deepSeek(id, key, d);
                case "openai" -> {
                    if (key.equals("temperature") || key.equals("top_p")) d.put("providerDefaultValue", 1);
                    if (key.equals("reasoning_effort")) {
                        if (id.startsWith("gpt-6") || id.startsWith("gpt-5.6"))
                            d.putArray("options").add("low").add("medium").add("high").add("max");
                        if (id.matches("gpt-(5[.][56]|6(-sol|-luna|[.]1-sol))(-.*)?"))
                            d.put("providerDefaultValue", "medium");
                    }
                }
                case "minimax" -> {
                    if (key.equals("temperature") || key.equals("top_p")) d.put("support", "unsupported");
                    if (key.equals("reasoning_effort")) d.put("providerDefaultValue", "max");
                }
                case "doubao" -> {
                    if (key.equals("temperature")) d.put("providerDefaultValue", 1);
                }
                case "google" -> {
                    if (key.equals("temperature") && id.startsWith("gemini-3")) d.put("providerDefaultValue", 1);
                }
                default -> { /* Leave unspecified defaults with the provider. */ }
            }
        }
        return definitions;
    }

    private static void qwen(String id, String key, ObjectNode d) {
        if (key.equals("top_k")) {
            d.put("max", 100).put("providerDefaultValue", 20);
            return;
        }
        if (!CatalogChatParameters.qwenThinking(id)) return;
        if (key.equals("thinking_mode")) d.put("providerDefaultValue", "enabled");
        if (key.equals("top_p")) d.putObject("providerDefaultsByThinkingMode")
                .put("enabled", 0.95).put("disabled", 0.8);
        if (key.equals("temperature")) {
            boolean standard = id.matches("qwen3[.][567]-.*");
            if (standard || id.matches("qwen(3[.]8-(max|flash)|4-(max|35b-a3b))(-.*)?"))
                d.putObject("providerDefaultsByThinkingMode")
                        .put("enabled", standard ? 0.6 : 1.0).put("disabled", 0.7);
        }
    }

    private static void deepSeek(String id, String key, ObjectNode d) {
        if (!CatalogChatParameters.deepSeekThinking(id)) return;
        if (key.equals("thinking_mode")) d.put("providerDefaultValue", "enabled");
        if (key.equals("reasoning_effort")) {
            d.put("providerDefaultValue", "high");
            d.putArray("options").add("low").add("high").add("max");
            blockWhen(d, "disabled", "开启思考后可调");
        }
        if (!Set.of("temperature", "top_p").contains(key)) return;
        d.put("providerDefaultValue", 1);
        boolean flashTopP = id.equals("deepseek-flash") && key.equals("top_p");
        if (key.equals("top_p"))
            d.put("min", flashTopP ? 0.95 : 0).put("exclusiveMin", !flashTopP).put("step", 0.01);
        blockWhen(d, flashTopP ? "disabled" : "enabled",
                flashTopP ? "开启思考后可调" : "关闭思考后可调");
    }

    private static void blockWhen(ObjectNode d, String mode, String reason) {
        d.putArray("disabledWhen").addObject()
                .put("key", "thinking_mode").put("equals", mode).put("reason", reason);
    }
}
