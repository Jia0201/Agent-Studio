package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class KnowledgeContractTest {
    @Test
    void validatesSharedCases() throws Exception {
        try (var stream = getClass().getResourceAsStream("/fixtures/knowledge-v1.json")) {
            for (var sample : new ObjectMapper().readTree(stream)) {
                String part = sample.path("part").asText();
                var validator = new ContractValidator("knowledge.v1.schema.json", part);
                assertEquals(
                        sample.path("valid").asBoolean(),
                        validator.valid(sample.get("value")),
                        part);
            }
        }
    }
}
