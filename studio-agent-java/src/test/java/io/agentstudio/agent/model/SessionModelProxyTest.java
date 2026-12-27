package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.io.InterruptedIOException;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class SessionModelProxyTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void pinTimeoutRecordsZeroAttemptsAndCancellationStillWins() {
        var transport = new SessionCall();
        var env = Map.of("STUDIO_PLATFORM_RESOURCE_URL", "http://127.0.0.1:1",
                "STUDIO_PLATFORM_RESOURCE_TOKEN", "x".repeat(32));
        var resolver = new PinnedModelResolver(Set.of(), env::get);
        var timing = SessionModelProxy.observe(transport, Long.MAX_VALUE);
        assertEquals(timing.start + 1, SessionModelProxy.firstDeadline(transport, Long.MAX_VALUE, 1));
        long expired = System.nanoTime() - 1;
        var failure = assertThrows(ModelFailure.class, () -> SessionModelProxy.prepare(transport,
                () -> resolver.resolveForSession("studio:" + "a".repeat(64), RuntimeKind.AGENTSCOPE,
                        null, transport, expired)));
        var event = JSON.createObjectNode();
        timing.writeTo(event);
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_TIMEOUT", failure.code());
        assertEquals(failure.code(), event.path("model_failure_code").asText());
        assertEquals(0, event.path("model_attempts").asInt(-1));
        assertTrue(event.has("model_elapsed_ms"));

        var cancelled = SessionModelProxy.observe(transport, Long.MAX_VALUE);
        assertThrows(InterruptedException.class, () -> SessionModelProxy.prepare(transport, () -> {
            transport.cancel();
            throw new InterruptedIOException();
        }));
        var interrupted = JSON.createObjectNode();
        cancelled.writeTo(interrupted);
        assertTrue(interrupted.has("model_elapsed_ms"));
        assertFalse(interrupted.has("model_failure_code"));
    }

    @Test void mediaGoesOnlyToCurrentUserInEachProviderFormat() throws Exception {
        var media = JSON.createArrayNode();
        media.addObject().put("name", "page.png").put("mimeType", "image/png").put("contentBase64", "YWJj");
        media.addObject().put("name", "正文.pdf").put("mimeType", "application/pdf").put("contentBase64", "ZGVm");
        for (boolean responses : new boolean[]{true, false}) {
            String key = responses ? "input" : "messages";
            var body = JSON.createObjectNode();
            var messages = body.putArray(key);
            messages.addObject().put("role", "user").put("content", "old");
            messages.addObject().put("role", "user").put("content", "now");
            messages.addObject().put("role", "tool").put("content", "observation");
            var sent = JSON.readTree(SessionModelProxy.attach(body.toString(), media, responses)).get(key);
            assertEquals(messages.get(0), sent.get(0));
            assertEquals(messages.get(2), sent.get(2));
            var parts = sent.at("/1/content");
            assertEquals("now", parts.at("/0/text").asText());
            assertEquals("data:image/png;base64,YWJj", parts.at(responses ? "/1/image_url" : "/1/image_url/url").asText());
            assertEquals("data:application/pdf;base64,ZGVm", parts.at(responses ? "/2/file_data" : "/2/file/file_data").asText());
            assertEquals("正文.pdf", parts.at(responses ? "/2/filename" : "/2/file/filename").asText());
            assertEquals(responses ? "input_file" : "file", parts.at("/2/type").asText());
        }
    }
}
