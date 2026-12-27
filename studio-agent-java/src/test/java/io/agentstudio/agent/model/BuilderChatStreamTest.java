package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.CompletionResult;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.StreamListener;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The same session proxy and loopback model gateway are used for strict and ordinary calls. */
class BuilderChatStreamTest {
    private static final String TEXT = "data: {\"choices\":[{\"delta\":{\"content\":\"{}\"}}]}\n\n";
    private static final String STOP = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n";
    private static final String DONE = "data: [DONE]\n\n";

    private CompletionResult request(String protocol, String type, String body, boolean strict) throws Exception {
        var attempts = new AtomicInteger();
        var vendor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String url = "http://127.0.0.1:" + vendor.getAddress().getPort() + "/v1";
        vendor.createContext("/", exchange -> {
            try (exchange) {
                attempts.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", type);
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        vendor.start();
        try {
            var model = new RuntimeModelConfig("builder", "fixture", url, UUID.randomUUID().toString(),
                    protocol, Duration.ofSeconds(5), null, null, null, Map.of());
            var input = List.of(ChatMessage.user("test"));
            var call = new SessionCall();
            return strict
                    ? SessionModelProxy.complete(model, Set.of(url), input, List.of(), call, new StreamListener() {}, null, true)
                    : SessionModelProxy.complete(model, Set.of(url), input, List.of(), call, null);
        } finally {
            vendor.stop(0);
            assertEquals(1, attempts.get(), "A partial proposal must never cause a second request");
        }
    }

    @Test
    void rejectsApparentJsonWithoutBothChatTerminalSignalsOrAfterAnError() {
        for (String end : List.of("", DONE, STOP,
                STOP.replace("stop", "length") + DONE, STOP.replace("stop", "content_filter") + DONE,
                STOP.replace("stop", "tool_calls") + DONE, STOP + TEXT + DONE,
                "event: error\ndata: {}\n\n" + STOP + DONE, STOP + "data: {\"error\":{}}\n\n" + DONE)) {
            assertThrows(IOException.class, () -> request("openai-chat", "text/event-stream", TEXT + end, true), end);
        }
    }

    @Test
    void acceptsUsageAfterStopAndPreservesOrdinaryChatCompatibility() throws Exception {
        String usage = "data: {\"choices\":[],\"usage\":{\"total_tokens\":8}}\n\n";
        assertEquals("{}", request("openai", "text/event-stream", TEXT + STOP + usage + DONE, true).text());
        assertEquals("{}", request("openai-chat", "text/event-stream", TEXT + DONE, false).text());
    }

    @Test
    void allowsCompletedToolStepsBeforeTheFinalProposal() throws Exception {
        String stream = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"f1","function":{"name":"read","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

                """;
        var result = request("openai-chat-full", "text/event-stream", stream + DONE, true);
        assertEquals("read", result.toolCalls().get(0).name());
    }

    @Test
    void validatesTheSameJsonResponseWithoutRetryingOrInventingStop() throws Exception {
        String json = "{\"choices\":[{\"message\":{\"content\":\"{}\"},\"finish_reason\":\"stop\"}]}";
        assertEquals("{}", request("openai-chat", "application/json", json, true).text());
        for (String reason : List.of("null", "\"length\"", "\"content_filter\"")) {
            assertThrows(IOException.class, () -> request("openai-chat", "application/json",
                    json.replace("\"stop\"", reason), true));
        }
    }

    @Test
    void responsesAndAnthropicRetainTheirNativeCompletionSignals() throws Exception {
        String responses = """
                data: {"type":"response.completed","response":{"id":"r1","status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"{}"}]}]}}

                """;
        String messages = """
                data: {"type":"message_start","message":{"id":"m1","type":"message","role":"assistant","content":[]}}

                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"{}"}}

                data: {"type":"content_block_stop","index":0}

                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"}}

                data: {"type":"message_stop"}

                """;
        assertEquals("{}", request("openai-responses", "text/event-stream", responses, true).text());
        assertEquals("{}", request("anthropic", "text/event-stream", messages, true).text());
    }
}
