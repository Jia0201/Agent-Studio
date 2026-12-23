package io.agentstudio.platform.models;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

class LiveModelRoutesTest {
    @ParameterizedTest
    @CsvSource({
        "openai, gpt-next, responses",
        "openai, o99-preview, responses",
        "openai, gpt-image-next, image image-edit",
        "openai, chatgpt-image-latest, image image-edit",
        "deepseek, deepseek-v99-pro, chat",
        "qwen, Qwen99.5-Max, chat",
        "qwen, qwen-image, image-async",
        "qwen, qwen-image-next, image-async",
        "qwen, wan99.5-t2v-preview, video",
        "glm, glm-next, chat",
        "xiaomi, mimo-v99-pro, chat",
        "google, gemini-next-flash, chat",
        "anthropic, claude-next, messages",
        "kimi, kimi-next, chat",
        "minimax, MiniMax-M99, chat",
        "doubao, doubao-seed-next-pro, chat"
    })
    void selectsOnlyRoutesForTheDiscoveredFamily(String provider, String model, String expected) {
        assertEquals(List.of(expected.split(" ")), LiveModelRoutes.routeIds(provider, model));
    }

    @ParameterizedTest
    @CsvSource({
        "openai, gpt-next-transcribe",
        "openai, gpt-realtime-next",
        "openai, text-embedding-next",
        "openai, unknown-next",
        "deepseek, deepseek-ocr-next",
        "qwen, deepseek-next",
        "qwen, qwen99-vl-embedding",
        "qwen, qwen99-reranker",
        "qwen, qwen-next-omni",
        "qwen, qwen-next-tts",
        "qwen, wan99-unsupported",
        "glm, glm-image-next",
        "xiaomi, mimo-next-asr",
        "google, gemini-next-flash-image",
        "google, gemini-next-native-audio",
        "minimax, MiniMax-Hailuo-next",
        "doubao, doubao-seedream-next",
        "doubao, doubao-seedance-next",
        "unknown, gpt-next"
    })
    void doesNotSendUnrecognizedOrSpecializedModelsToChat(String provider, String model) {
        assertEquals(List.of(), LiveModelRoutes.routeIds(provider, model));
    }
}
