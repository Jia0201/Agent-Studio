package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProviderModelsContractTest {
    @Test
    void liveDiscoveryAndImport() throws Exception {
        try (var input = getClass().getResourceAsStream("/fixtures/provider-models.json")) {
            int index = 0;
            for (var row : new ObjectMapper().readTree(input)) {
                var validator = new ContractValidator(
                        "provider-models.v1.schema.json", row.path("kind").asText());
                var data = (ObjectNode) row.path("input");
                if (data.has("apiKey")) data.put("apiKey", UUID.randomUUID().toString());
                assertEquals(row.path("valid").asBoolean(), validator.valid(data),
                        "case " + index++);
            }
        }
    }
}
