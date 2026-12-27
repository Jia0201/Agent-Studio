package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentstudio.agent.runtime.support.SessionCall;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.CompletionResult;
import java.util.List;
import org.junit.jupiter.api.Test;

class DebugCaptureTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void signedLinksAndEncodedCredentialsArePrivateEvenWithoutPiiMasking() {
        String marker = java.util.UUID.randomUUID() + "+/?";
        var bytes = marker.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (boolean mask : List.of(false, true)) {
            var capture = new DebugCapture(true, mask);
            var call = new SessionCall();
            for (var form : List.of(java.util.Base64.getEncoder().encodeToString(bytes),
                    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
                    java.net.URLEncoder.encode(marker, java.nio.charset.StandardCharsets.UTF_8))) {
                var event = JSON.createObjectNode();
                var body = JSON.createObjectNode().put("model", "test");
                body.putArray("messages").addObject().put("role", "user").put("content", "订单 " + form);
                capture.begin(call);
                DebugCapture.request(call, body, marker);
                DebugCapture.response(call, new CompletionResult(form, "", List.of(), "stop"), marker);
                capture.finish(call, event);
                assertFalse(event.toString().contains(form));
                assertTrue(event.at("/debugDetails/request").asText().contains("订单"));
                assertTrue(event.at("/debugDetails/response").asText().contains("[REDACTED]"));
            }
            for (String param : List.of("X-Amz-Signature", "X-Goog-Credential", "q-signature", "sig")) {
                var event = JSON.createObjectNode();
                String url = "https://asset.example.invalid/a?" + param + "=" + marker;
                capture.field(event, "input", JSON.createObjectNode().put("url", url).put("order", "A01"));
                capture.field(event, "output", url);
                assertFalse(event.toString().contains(marker));
                assertTrue(event.toString().contains("A01"));
            }
        }
    }

    @Test void alwaysProtectCredentialsAndReasoningAndOptionallyMaskPersonalData() {
        for (boolean mask : List.of(false, true)) {
            var capture = new DebugCapture(true, mask);
            var call = new SessionCall();
            var event = JSON.createObjectNode();
            capture.begin(call);
            var body = JSON.createObjectNode().put("model", "test").put("max_tokens", 1024)
                    .put("apiKey", "fixture-private").put("unknownExtension", "fixture-extra");
            body.putArray("messages").addObject().put("role", "user").put("reasoning_content", "hidden-thought")
                    .put("content", "alice@example.org 13800001234 fixture-key");
            DebugCapture.request(call, body, "fixture-key");
            DebugCapture.response(call, new CompletionResult("ok", "hidden-thought", List.of(), "stop"), "fixture-key");
            capture.finish(call, event);
            capture.field(event, "input", "Authorization: Bearer fixture-secret");
            capture.field(event, "output", "x".repeat(20000));
            assertFalse(event.toString().contains("fixture-"));
            assertFalse(event.toString().contains("hidden-thought"));
            assertTrue(event.toString().contains("1024"));
            assertEquals(!mask, event.toString().contains("13800001234"));
            assertEquals(!mask, event.toString().contains("alice@example.org"));
            assertEquals(16000, event.at("/debugDetails/output").asText().length());
            assertTrue(event.at("/debugDetails/outputTruncated").asBoolean());
        }
    }
}
