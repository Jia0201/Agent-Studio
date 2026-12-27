package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class BuiltinAgentContractTest {
    @Test
    void validatesSharedCatalogEntries() throws Exception {
        var contract = new ContractValidator("builtin-agent.v1.schema.json");
        try (var stream = getClass().getResourceAsStream("/fixtures/builtin-agent.json")) {
            var cases = new ObjectMapper().readTree(stream);
            for (var sample : cases.required("valid")) assertTrue(contract.valid(sample));
            for (var sample : cases.required("invalid")) assertFalse(contract.valid(sample));
        }
    }
}
