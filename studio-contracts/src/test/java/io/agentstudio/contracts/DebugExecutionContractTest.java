package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class DebugExecutionContractTest {
    @Test void validateSharedDebugFixtures() throws Exception {
        var validator = new ContractValidator("debug-execution-details.v1.schema.json");
        var mapper = new ObjectMapper();
        try (var in = getClass().getResourceAsStream("/fixtures/debug-execution-details.json")) {
            for (var sample : mapper.readTree(in))
                assertEquals(sample.path("valid").asBoolean(), validator.valid(sample.get("input")),
                        sample.path("name").asText());
        }
        assertFalse(validator.valid(mapper.createObjectNode().put("input", "a".repeat(16001))));
    }
}
