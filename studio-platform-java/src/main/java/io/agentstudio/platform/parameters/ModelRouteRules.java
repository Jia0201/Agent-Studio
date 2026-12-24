package io.agentstudio.platform.parameters;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Maps vendor-reported IDs to existing adapters. An unknown family stays unselectable. */
public final class ModelRouteRules {
    private static final Pattern SPECIALIZED = Pattern.compile(
            "(?:^|[-_.:/])(?:audio|voice|speech|tts|asr|transcri\\w*|realtime|live|omni|music"
                    + "|embed\\w*|rerank\\w*|moderation|ocr|image|video|seedream|seedance|seededit"
                    + "|hailuo|cogview|cogvideox)(?:$|[-_.:/])");
    private static final List<String> CHAT = List.of("chat");

    private ModelRouteRules() {}

    public static List<String> routeIds(String providerId, String modelId) {
        String id = modelId.toLowerCase(Locale.ROOT);
        if (providerId.equals("openai") && id.matches("(chat)?gpt-image(-.*)?"))
            return List.of("image", "image-edit");
        if (providerId.equals("qwen")) {
            if (id.matches("qwen[0-9.]*-image(-.*)?")) return List.of("image-async");
            if (id.matches("wan[0-9.]*-[ti]2v(-.*)?")) return List.of("video");
        }
        if (SPECIALIZED.matcher(id).find()) return List.of();
        return switch (providerId) {
            case "openai" -> id.matches("(gpt-|codex-|o[0-9]).*") ? List.of("responses") : List.of();
            case "anthropic" -> id.startsWith("claude-") ? List.of("messages") : List.of();
            case "deepseek" -> id.startsWith("deepseek-") ? CHAT : List.of();
            case "qwen" -> id.matches("qwen[0-9.]*-.*") ? CHAT : List.of();
            case "glm" -> id.startsWith("glm-") ? CHAT : List.of();
            case "xiaomi" -> id.startsWith("mimo-") ? CHAT : List.of();
            case "google" -> id.startsWith("gemini-") ? CHAT : List.of();
            case "kimi" -> id.startsWith("kimi-") || id.startsWith("moonshot-") ? CHAT : List.of();
            case "minimax" -> id.startsWith("minimax-") ? CHAT : List.of();
            case "doubao" -> id.startsWith("doubao-") ? CHAT : List.of();
            default -> List.of();
        };
    }
}
