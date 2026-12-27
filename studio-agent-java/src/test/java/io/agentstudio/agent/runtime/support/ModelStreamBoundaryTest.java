package io.agentstudio.agent.runtime.support;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class ModelStreamBoundaryTest implements OpenAiCompatibleClient.StreamListener {
    private int progress;

    @Override public void onProgress() { progress++; }

    private OpenAiCompatibleClient.CompletionResult parse(String sse) throws Exception {
        var model = new RuntimeModelConfig("fixture", "chat", "https://model.invalid", UUID.randomUUID().toString(),
                "openai-chat", Duration.ofSeconds(10), null, null, null, Map.of());
        return OpenAiCompatibleClient.parseStream(model, new AtomicBoolean(), this,
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)));
    }

    @Test void ignoresToolPlaceholdersButPreservesRealFragments() throws Exception {
        var result = parse("""
                data: {"choices":[{"delta":{"tool_calls":[{},{"index":0},{"index":1,"function":{"arguments":""}}]}}]}
                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"c"}]}}]}
                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"name":"lookup"}}]}}]}
                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"{}"}}]},"finish_reason":"tool_calls"}]}
                data: {"choices":[],"usage":{"total_tokens":3}}
                data: [DONE]
                """);
        assertEquals(3, progress);
        assertEquals(1, result.toolCalls().size());
        assertEquals(new OpenAiCompatibleClient.ToolCall("c", "lookup", "{}"), result.toolCalls().get(0));
    }

    @Test void ordinaryChatRejectsTextAndToolsAfterFinishEvenWithDone() {
        String first = "data: {\"choices\":[{\"delta\":{\"content\":\"finished\"},\"finish_reason\":\"stop\"}]}\n";
        for (String late : new String[]{"{\"content\":\"late\"}", "{\"tool_calls\":[{\"id\":\"extra\"}]}"}) {
            String stream = first + "data: {\"choices\":[{\"delta\":" + late + "}]}\ndata: [DONE]\n";
            assertThrows(IOException.class, () -> parse(stream));
        }
        assertEquals(2, progress);
    }
}
