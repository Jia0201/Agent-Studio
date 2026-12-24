package io.agentstudio.platform.parameters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Set;

/** Image input is independent of image generation and of the provider's wire protocol. */
public final class ModelCatalogVision {
    private ModelCatalogVision() {}

    public static boolean supports(String provider, JsonNode config) {
        String id = config.path("model").asText("").toLowerCase(Locale.ROOT);
        var routes = ModelRouteRules.routeIds(provider, id);
        for (var operation : config.at("/capabilities/operations")) {
            String op = operation.asText();
            String adapter = config.path("endpointConfig").path(op).path("adapter").asText();
            if (op.equals("video") && adapter.equals("dashscope-video")
                    && routes.contains("video") && id.matches("wan[0-9.]*-i2v(-.*)?")) return true;
            if (!op.equals("chat") || routes.stream().noneMatch(Set.of("chat", "messages", "responses")::contains)
                    || !Set.of("openai", "openai-responses", "anthropic").contains(adapter)) continue;
            if (id.matches(".*-(?:text-only|instruct-text|chat-only)(?:-.*)?")) continue;
            return switch (provider) {
                case "openai" -> id.matches("(?:gpt-(?:4o|4[.]1|4[.]5|4-turbo|[56](?:[.]\\d+)?)|o3|o4-mini)(?:-.*)?")
                        && !id.startsWith("o3-mini") && !id.contains("-codex-text");
                case "qwen" -> id.matches("qwen(?:[0-9.]*-vl|3[.][5-8]|4(?:[.]\\d+)?)(?:-.*)?");
                case "anthropic" -> id.matches("claude-(?:[3-5]|(?:opus|sonnet|haiku)-[4-5])(?:-.*)?");
                case "deepseek" -> id.matches("deepseek-(?:flash|v4-flash(?:-vision-exp)?|v4[.]1-flash(?:-1214)?)");
                case "google" -> id.matches("gemini-(?:1[.]5|[234](?:[.]\\d+)?|pro-vision)(?:-.*)?");
                case "glm" -> id.matches("glm-(?:[0-9.]+v|5[.]4|5[.]3-flashx?)(?:-.*)?");
                case "kimi" -> id.matches("(?:kimi-k(?:2[.](?:[56]|7-code)|3(?:[.]\\d+)?)|moonshot-v1-.*-vision)(?:-.*)?");
                case "xiaomi" -> id.matches("mimo-(?:vl|v2[.]5|v2[.]6-(?:flash|pro(?:-ultraspeed)?))");
                case "minimax" -> id.matches("minimax-m(?:3(?:[.]1-flash)?|4)(?:-.*)?");
                case "doubao" -> id.contains("-vision-") || id.matches("doubao-seed-(?:1-8|2-[012])(?:-.*)?");
                default -> false;
            };
        }
        return false;
    }

    /** Repair legacy catalog imports at read time, without rewriting versions or manual settings. */
    public static JsonNode capabilities(JsonNode deployment, JsonNode provider) {
        var config = deployment.path("config");
        var caps = config.path("capabilities");
        String modelId = deployment.path("catalogModelId").asText("");
        if (caps instanceof ObjectNode object && !caps.path("vision").asBoolean()
                && !deployment.path("visionConfigured").asBoolean()
                && !modelId.isBlank() && modelId.equals(config.path("model").asText())
                && deployment.hasNonNull("catalogRevision") && deployment.hasNonNull("publicModelVersionId")
                && provider != null && supports(provider.path("catalogProviderId").asText(""), config))
            return object.deepCopy().put("vision", true);
        return caps;
    }
}
