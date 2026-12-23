package io.agentstudio.platform.parameters;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Set;

/** Only the implemented chat adapters, never an arbitrary OpenAI-compatible URL. */
public final class CatalogChatParameters {
    private CatalogChatParameters() {}

    // Old live imports have no provider slug on the deployment. The platform fixed the
    // dialect and adapter at import, and drops the catalog identity on a model/URL change.
    static String provider(JsonNode model) {
        var endpoint = model.at("/config/endpointConfig/chat");
        String mid = model.path("catalogModelId").asText("");
        if (mid.isBlank() || !mid.equals(model.at("/config/model").asText())
                || !model.hasNonNull("publicModelVersionId") || !model.hasNonNull("catalogRevision"))
            return "";
        String id = mid.toLowerCase(Locale.ROOT);
        return switch (endpoint.path("adapter").asText()) {
            case "openai-responses" -> "openai";
            case "anthropic" -> id.startsWith("claude-") ? "anthropic" : "";
            case "openai" -> switch (endpoint.path("parameterDialect").asText()) {
                case "qwen", "deepseek", "kimi" -> endpoint.path("parameterDialect").asText();
                case "mimo" -> "xiaomi";
                case "gemini" -> "google";
                case "standard" -> {
                    if (id.startsWith("glm-")) yield "glm";
                    if (id.startsWith("minimax-")) yield "minimax";
                    if (id.startsWith("doubao-")) yield "doubao";
                    if (id.startsWith("gpt-")) yield "openai";
                    yield "";
                }
                default -> "";
            };
            default -> "";
        };
    }

    public static ArrayNode legacyDefinitions(JsonNode model) {
        if (!model.path("parameterContracts").isObject() || !model.path("parameterContracts").isEmpty()
                || !model.at("/config/capabilities/parameters").isEmpty()) return JSON.createArrayNode();
        String provider = provider(model);
        return provider.isEmpty() ? JSON.createArrayNode()
                : definitions(provider, model.path("catalogModelId").asText().toLowerCase(Locale.ROOT));
    }

    public static ObjectNode contracts(String provider, String modelId) {
        var contracts = JSON.createObjectNode();
        contracts.putObject("chat").set("definitions", definitions(provider, modelId.toLowerCase(Locale.ROOT)));
        return contracts;
    }

    static boolean qwenThinking(String id) {
        return id.matches("qwen(3[.][5-8]|4)-.*")
                && !id.contains("instruct") && !id.contains("thinking") && !id.contains("coder");
    }

    static boolean deepSeekThinking(String id) {
        return id.equals("deepseek-flash") || id.startsWith("deepseek-v4-");
    }

    private static boolean sampling(String provider, String id) {
        return switch (provider) {
            case "qwen", "glm", "xiaomi", "google" -> true;
            // These GPT-5 base models default to no reasoning. Do not infer that for Pro,
            // Codex or a newly released variant of the same generation.
            case "openai" -> id.matches("gpt-(4([.][0-9]+|o)?|3[.]5)(-.*)?")
                    || id.matches("gpt-5[.][124](-[0-9]{4}-[0-9]{2}-[0-9]{2})?");
            case "deepseek" -> deepSeekThinking(id) || id.equals("deepseek-chat") || id.startsWith("deepseek-v3");
            case "anthropic" -> id.matches("claude-(3-.*|(haiku|sonnet|opus)-4(-[0-6])?(-[0-9]{8})?)");
            case "kimi" -> id.startsWith("moonshot-v1-");
            case "doubao" -> id.startsWith("doubao-seed-") && !id.startsWith("doubao-seed-2-2-turbo")
                    && !id.startsWith("doubao-seed-2-0-pro");
            default -> false;
        };
    }

    private static ArrayNode definitions(String provider, String id) {
        boolean sampling = sampling(provider, id);
        boolean deepSeek = provider.equals("deepseek") && deepSeekThinking(id);
        boolean thinking = deepSeek || provider.equals("qwen") && qwenThinking(id);
        boolean effort = deepSeek || provider.equals("minimax") && id.matches("minimax-m(4|3[.]1-flash)(-.*)?")
                || provider.equals("openai") && id.matches("gpt-(5[.][56]|6([.][0-9]+)?)(-.*)?");
        var definitions = JSON.createArrayNode();
        for (var template : ModelParameters.metadata.path("chat")) {
            String key = template.path("key").asText();
            boolean supported = switch (key) {
                case "system", "max_tokens" -> true;
                case "temperature", "top_p" -> sampling;
                case "top_k" -> sampling && Set.of("qwen", "anthropic").contains(provider);
                case "thinking_mode" -> thinking;
                case "reasoning_effort" -> effort;
                default -> false;
            };
            if (!supported) continue;
            ObjectNode d = template.deepCopy();
            if (key.equals("temperature")) {
                if (provider.equals("qwen")) d.put("exclusiveMax", true);
                if (Set.of("anthropic", "kimi").contains(provider)) d.put("max", 1);
                if (provider.equals("xiaomi")) d.put("max", 1.5);
            }
            if (key.equals("top_p")) {
                if (Set.of("qwen", "deepseek").contains(provider)) d.put("exclusiveMin", true);
                if (provider.equals("xiaomi")) d.put("min", 0.01);
            }
            if (key.equals("temperature") || key.equals("top_p")) d.put("step", 0.01);
            if (key.equals("top_k") && provider.equals("qwen")) d.put("max", 100);
            if (key.equals("reasoning_effort")) {
                var values = d.putArray("options").add("low");
                if (!deepSeek) values.add("medium");
                values.add("high").add("max");
            }
            definitions.add(d);
        }
        return definitions;
    }
}
