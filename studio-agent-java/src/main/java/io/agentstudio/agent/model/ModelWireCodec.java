package io.agentstudio.agent.model;

import io.agentstudio.agent.runtime.support.SessionCall;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

import okhttp3.Request;

/** One codec per request. The provider SPI and the isolated gateway share the same wire contract. */
abstract class ModelWireCodec {
    static ModelWireCodec forProtocol(String protocol, String key) {
        return switch (protocol) {
            case "anthropic" -> new AnthropicCodec(key);
            case "openai-responses" -> new ResponsesCodec(key);
            case "openai", "openai-chat", "openai-chat-full" -> null;
            default -> throw new IllegalArgumentException("Unsupported model protocol");
        };
    }

    /** Do not copy headers, URLs or auth from a model request. Even 503 Retry-After must not replay. */
    static Request outgoing(String protocol, String url, String key, String json, boolean stream) {
        var request = new Request.Builder().url(url)
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .post(SessionCall.once(json.getBytes(StandardCharsets.UTF_8)));
        if ("anthropic".equals(protocol)) {
            request.header("x-api-key", key).header("anthropic-version", "2023-06-01");
        } else {
            request.header("Authorization", "Bearer " + key);
        }
        return request.build();
    }

    abstract String request(String chat, boolean stream) throws IOException;

    abstract String complete(String data, boolean stream) throws IOException;

    /** Emit at most one normalized chunk per event. Return true only at verified completion. */
    abstract boolean event(String data, Consumer<String> send) throws IOException;
}
