package io.agentstudio.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Verify the actual request rewrite without opening a listener or sending a request. */
class PinnedVendorRequestTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ENDPOINT = "http://127.0.0.1:1/exact-entry";

    @Test void anthropicKeepsSdkVersionAndUsesOnlyTheFrozenCredential() throws Exception {
        var parameters = JSON.readTree("""
            {"max_tokens":4096,"thinking":{"type":"enabled","budget_tokens":1024}}
            """);
        try (var transport = new AnthropicPinnedTransport(ENDPOINT, "frozen-key", parameters,
            Set.of(ENDPOINT), Duration.ofSeconds(1))) {
            var sdk = com.anthropic.core.http.HttpRequest.builder()
                .method(com.anthropic.core.http.HttpMethod.POST).baseUrl("https://adapter.invalid")
                .addPathSegments("v1", "messages")
                .putHeader("Anthropic-Version", "2099-01-01")
                .putHeader("x-api-key", "discard-sdk-key").putHeader("Authorization", "discard")
                .body(com.anthropic.core.http.HttpRequestBody.ofJson(Map.of("messages", List.of(), "system", "")))
                .build();
            var request = transport.rewrite(sdk);
            assertEquals(ENDPOINT, request.url().toString());
            assertEquals(List.of("2099-01-01"), request.headers().values("anthropic-version"));
            assertEquals("frozen-key", request.header("x-api-key"));
            assertNull(request.header("Authorization"));
            var body = new okio.Buffer();
            request.body().writeTo(body);
            var decoded = JSON.readTree(body.readUtf8());
            assertEquals(parameters.path("thinking"), decoded.path("thinking"));
            assertEquals(4096, decoded.path("max_tokens").asInt());
            assertFalse(decoded.has("system"));
            var missingVersion = sdk.toBuilder().removeHeaders("anthropic-version").build();
            assertEquals("ANTHROPIC_VERSION_REQUIRED",
                assertThrows(IOException.class, () -> transport.rewrite(missingVersion)).getMessage());
        }
    }
}
