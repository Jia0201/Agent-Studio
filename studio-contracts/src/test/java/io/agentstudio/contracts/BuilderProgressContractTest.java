package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class BuilderProgressContractTest {
    @Test
    void draftProgressUsesTheSharedExamples() throws Exception {
        var validator = new ContractValidator("agent-builder.v1.schema.json", "draftProgress");
        try (var input = getClass().getResourceAsStream("/fixtures/agent-builder-steps.json")) {
            var cases = new ObjectMapper().readTree(input).required("draftProgress");
            for (var sample : cases.required("valid")) assertTrue(validator.valid(sample));
            for (var sample : cases.required("invalid")) assertFalse(validator.valid(sample));
        }
    }
}
