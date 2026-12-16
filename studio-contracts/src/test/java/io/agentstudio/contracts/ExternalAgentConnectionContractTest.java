package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.HashMap;

class ExternalAgentConnectionContractTest {
    @Test
    void validatesSharedCases() throws Exception {
        var validators = new HashMap<String, ContractValidator>();
        try (var stream = getClass().getResourceAsStream("/fixtures/external-agent-connections.json")) {
            var cases = new ObjectMapper().readTree(stream).path("cases");
            assertFalse(cases.isEmpty());
            for (var example : cases) {
                var validator = validators.computeIfAbsent(
                        example.path("definition").asText(),
                        name -> new ContractValidator("external-agent-connection.v1.schema.json", name));
                assertEquals(example.path("valid").asBoolean(), validator.valid(example.get("value")),
                        example.path("name").asText());
            }
        }
    }
}
