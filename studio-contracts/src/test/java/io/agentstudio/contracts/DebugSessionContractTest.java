package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class DebugSessionContractTest {
    @Test
    void builderAndApplicationSessionsShareTheListContract() throws Exception {
        try (var input = getClass().getResourceAsStream("/fixtures/agent-debug-sessions-v1.json")) {
            var examples = new ObjectMapper().readTree(input);
            for (String name : new String[] {"session", "page"}) {
                var validator = new ContractValidator("agent-debug-sessions.v1.schema.json", name);
                var cases = examples.required(name);
                for (var sample : cases.required("valid")) assertTrue(validator.valid(sample));
                for (var sample : cases.required("invalid")) assertFalse(validator.valid(sample));
            }
        }
    }
}
