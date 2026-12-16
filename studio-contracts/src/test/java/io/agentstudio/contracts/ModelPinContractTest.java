package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ModelPinContractTest {
    @Test
    void sharedPinCases() throws Exception {
        var validator = new ContractValidator("model-pin.v1.schema.json");
        try (var in = getClass().getResourceAsStream("/fixtures/model-pin.json")) {
            for (var sample : new ObjectMapper().readTree(in)) {
                assertEquals(sample.path("valid").asBoolean(),
                        validator.valid(sample.path("input")), sample.path("name").asText());
            }
        }
    }
}
