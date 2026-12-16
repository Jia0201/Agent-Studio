package io.agentstudio.platform.models;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import okhttp3.Call;

import org.junit.jupiter.api.Test;

class CredentialSafeStreamTest {
    @Test
    void protectsSplitKeysIncludingRepeatedPrefixesAndFiltersUsage() throws Exception {
        String secret = "aba" + "bac";
        var output = new StringBuilder();
        var usage = ModelConversations.object();
        var sink = new ModelProvider.Sink() {
            public void call(Call call) {}
            public void delta(String text) { output.append(text); }
            public void usage(JsonNode value) { usage.setAll((com.fasterxml.jackson.databind.node.ObjectNode) value); }
        };
        var filter = new CredentialSafeStream(secret, sink);
        String text = "正常-abab" + secret + secret + "-🙂-abab";
        for (int i = 0; i < text.length(); i++) {
            filter.delta(text.substring(i, i + 1));
            assertFalse(output.toString().contains(secret));
        }
        filter.finish();
        assertEquals(text.replace(secret, "[REDACTED]"), output.toString());
        filter.usage(ModelConversations.object().put("trace", secret).put("total_tokens", 0));
        assertFalse(usage.has("trace"));
        assertEquals(0, usage.path("total_tokens").asInt(-1));
    }
}
