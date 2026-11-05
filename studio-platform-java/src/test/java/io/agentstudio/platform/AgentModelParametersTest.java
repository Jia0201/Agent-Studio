package io.agentstudio.platform;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentModelParametersTest {
    private JsonNode fixture() throws Exception {
        return ConfigurationStore.JSON.readTree(getClass().getResourceAsStream("/fixtures/agent-model-parameters.json"));
    }

    @Test void adapterValidationUsesSharedPositiveAndNegativeCases() throws Exception {
        for (var sample : fixture().path("adapterCases")) {
            String adapter = sample.path("adapter").asText();
            var parameters = sample.path("parameters");
            if (sample.path("valid").asBoolean()) {
                assertDoesNotThrow(() -> AgentModelParameters.validate(adapter, parameters), sample.path("name").asText());
            } else {
                var failure = assertThrows(ConfigurationStore.Failure.class,
                    () -> AgentModelParameters.validate(adapter, parameters), sample.path("name").asText());
                if (sample.has("error")) assertEquals(sample.path("error").asText(), failure.getMessage());
            }
        }
    }

    @Test void everyAllowedAndUnsupportedKeyMatchesTheSharedFixture() throws Exception {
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
                var parameters = ConfigurationStore.JSON.createObjectNode();
                if (entry.getKey().equals("anthropic")) parameters.put("max_tokens", 4096);
                parameters.set(value.getKey(), value.getValue());
                if (expected.contains(value.getKey()))
                    assertDoesNotThrow(() -> AgentModelParameters.validate(entry.getKey(), parameters));
                else assertThrows(ConfigurationStore.Failure.class,
                    () -> AgentModelParameters.validate(entry.getKey(), parameters));
            }
            var untrusted = ConfigurationStore.JSON.createObjectNode().put("api_key", "never");
            assertThrows(ConfigurationStore.Failure.class, () -> AgentModelParameters.validate(entry.getKey(), untrusted));
        }
    }
}
