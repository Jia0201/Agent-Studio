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
        "openai, text-embedding-next, embedding",
        "openai, gpt-next-transcribe, asr",
        "openai, tts-1-hd, tts",
        "openai, whisper-1, asr",
        "deepseek, deepseek-v99-pro, chat",
        "qwen, Qwen99.5-Max, chat",
        "qwen, qwen-image, image-async",
        "qwen, qwen-image-next, image-async",
        "qwen, wan99.5-t2v-preview, video",
        "qwen, text-embedding-v4, embedding",
        "qwen, Qwen3.7-text-embedding, embedding",
        "qwen, qwen99-vl-embedding, multimodal-embedding",
        "qwen, tongyi-embedding-vision-flash, multimodal-embedding",
        "qwen, multimodal-embedding-v1, multimodal-embedding",
        "qwen, qwen3-rerank, rerank",
        "qwen, qwen3.7-text-rerank, rerank",
        "qwen, gte-rerank-v2, rerank",
        "glm, glm-next, chat",
        "glm, embedding-3, embedding",
        "google, gemini-embedding-2, embedding",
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
        "openai, gpt-realtime-next",
        "openai, unknown-next",
        "deepseek, deepseek-ocr-next",
        "qwen, deepseek-next",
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
