package io.agentstudio.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModelParametersTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private JsonNode fixture() throws Exception {
        return JSON.readTree(getClass().getResourceAsStream("/fixtures/agent-model-parameters.json"));
    }

    private void transport(String adapter, JsonNode parameters) throws Exception {
        String endpoint = "http://127.0.0.1:1/controlled";
        var allowed = Set.of(endpoint);
        var timeout = Duration.ofSeconds(1);
        switch (adapter) {
            case "anthropic" -> new AnthropicPinnedTransport(endpoint, "controlled", parameters, allowed, timeout).close();
            case "openai-responses" -> new ResponsesPinnedTransport(endpoint, "controlled", parameters, allowed, timeout).close();
            default -> PinnedModelTransport.configured("https://unused.invalid/v1", endpoint, allowed, timeout, parameters);
        }
    }

    @Test void eachTransportRejectsTheSharedCounterexamplesBeforeAnyRequest() throws Exception {
        for (var sample : fixture().path("adapterCases")) {
            String adapter = sample.path("adapter").asText();
            var parameters = sample.path("parameters");
            if (sample.path("valid").asBoolean()) {
                assertDoesNotThrow(() -> transport(adapter, parameters), sample.path("name").asText());
            } else {
                var failure = assertThrows(IllegalArgumentException.class,
                    () -> transport(adapter, parameters), sample.path("name").asText());
                if (sample.has("error")) assertEquals(sample.path("error").asText(), failure.getMessage());
            }
        }
    }

    @Test void actualTransportAllowlistsMatchTheSharedFixture() throws Exception {
        var fixture = fixture();
        var adapters = fixture.path("adapters").fields();
        while (adapters.hasNext()) {
            var entry = adapters.next();
            var expected = new HashSet<String>();
            entry.getValue().path("parameters").forEach(key -> expected.add(key.asText()));
            assertEquals(expected, ModelParameterKeys.PARAMETERS.get(entry.getKey()));
            var values = fixture.path("parameterValues").fields();
            while (values.hasNext()) {
                var value = values.next();
                var parameters = JSON.createObjectNode();
                if (entry.getKey().equals("anthropic")) parameters.put("max_tokens", 4096);
                parameters.set(value.getKey(), value.getValue());
                if (expected.contains(value.getKey())) assertDoesNotThrow(() -> transport(entry.getKey(), parameters));
                else assertThrows(IllegalArgumentException.class, () -> transport(entry.getKey(), parameters));
            }
            var untrusted = JSON.createObjectNode().put("api_key", "never");
            assertThrows(IllegalArgumentException.class, () -> transport(entry.getKey(), untrusted));
        }
    }
}
