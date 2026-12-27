package io.agentstudio.platform.parameters;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Suggest routes only for recognized families. Unknown IDs stay in the live directory. */
public final class ModelRouteRules {
    private static final Pattern SPECIALIZED = Pattern.compile(
            "(?:^|[-_.:/])(?:audio|voice|speech|tts|asr|transcri\\w*|realtime|live|omni|music"
                    + "|embed\\w*|rerank\\w*|moderation|ocr|image|video|seedream|seedance|seededit"
                    + "|hailuo|cogview|cogvideox)(?:$|[-_.:/])");
    private static final List<String> CHAT = List.of("chat");

    private ModelRouteRules() {}

    public static List<String> routeIds(String providerId, String modelId) {
        String id = modelId.toLowerCase(Locale.ROOT);
        if (providerId.equals("google") && id.matches("(gemini-|text-)?embedding(-.*)?"))
            return List.of("embedding");
        if (providerId.equals("glm") && id.startsWith("embedding-")) return List.of("embedding");
        if (providerId.equals("openai")) {
            if (id.matches("(chat)?gpt-image(-.*)?")) return List.of("image", "image-edit");
            if (id.startsWith("text-embedding-")) return List.of("embedding");
            if (id.matches("(tts|gpt-.*-tts)(-.*)?")) return List.of("tts");
            if (id.matches("(whisper|gpt-.*-transcribe)(-.*)?")) return List.of("asr");
        }
        if (providerId.equals("qwen")) {
            if (id.matches("(text-embedding|qwen[0-9.]*-(text-)?embedding)(-.*)?"))
                return List.of("embedding");
            if (id.matches("(multimodal-embedding|tongyi-embedding-vision|qwen[0-9.]*-vl-embedding)(-.*)?"))
                return List.of("multimodal-embedding");
            if (id.matches("(gte|qwen[0-9.]*(-(text|vl))?)-rerank(-.*)?"))
                return List.of("rerank");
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
