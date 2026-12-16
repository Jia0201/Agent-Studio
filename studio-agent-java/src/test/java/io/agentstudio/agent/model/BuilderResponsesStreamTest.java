package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.StreamListener;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

class BuilderResponsesStreamTest {
    private final String credential = UUID.randomUUID().toString();
    private final List<String> deltas = new ArrayList<>();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static String frame(String event) {
        return "data: " + event + "\r\n\r\n";
    }

    private static String delta(String text) {
        return frame(JSON.createObjectNode().put("type", "response.output_text.delta").put("delta", text).toString());
    }

    private String read(String raw) throws Exception {
        var config = new RuntimeModelConfig("builder", "fixture", "https://example.org/v1/responses",
                credential, "openai-responses", Duration.ofSeconds(5), null, null, null, Map.of());
        var frames = new SessionModelProxy.ResponsesFrames(new ResponsesCodec(credential));
        var listener = new StreamListener() {
            @Override public void onTextDelta(String text) { deltas.add(text); }
        };
        return OpenAiCompatibleClient.parseStream(config, new AtomicBoolean(), listener,
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8)), frames).text();
    }

    @Test
    void keepsOnlyOutputTextAndRequiresVerifiedCompletion() throws Exception {
        var events = ": keepalive\n\n" + frame("""
                {"type":"response.reasoning.delta","delta":"internal"}""")
                + delta("订单") + frame("""
                {"type":"response.completed","response":{"id":"r","status":"completed",
                 "output":[{"type":"message","content":[{"type":"output_text","text":"订单客服"}]}]}}"""
                        .replace("\n", ""));
        assertEquals("订单客服", read(events));
        assertEquals(List.of("订单", "客服"), deltas);
    }

    @Test
    void neverAcceptsATruncatedOrFailedResponse() {
        for (String end : List.of("", frame("[DONE]"), frame("{\"type\":\"response.failed\"}")))
            assertThrows(IOException.class, () -> read(delta("部分") + end));
    }

    @Test
    void suppressesSplitCredentialBeforeAnyFragmentReachesTheBuilder() {
        assertThrows(IOException.class, () -> read(delta("内容" + credential.substring(0, 8))
                + delta(credential.substring(8))));
        assertEquals(List.of("内容"), deltas);
    }
}
