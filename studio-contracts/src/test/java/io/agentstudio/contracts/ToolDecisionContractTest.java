package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ToolDecisionContractTest {
    @Test
    void validatesSharedExamples() throws Exception {
        var validator = new ContractValidator("tool-decision.v1.schema.json");
        try (var examples = getClass().getResourceAsStream("/fixtures/tool-decision.json")) {
            for (var example : new ObjectMapper().readTree(examples).path("cases"))
                assertEquals(example.path("valid").asBoolean(), validator.valid(example.get("input")),
                        example.path("name").asText());
        }
    }
}
