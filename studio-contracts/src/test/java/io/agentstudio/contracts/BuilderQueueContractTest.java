package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class BuilderQueueContractTest {
    @Test
    void queueCommandsUseTheSharedExamples() throws Exception {
        var validator = new ContractValidator("agent-builder.v1.schema.json", "queueCommand");
        try (var input = getClass().getResourceAsStream("/fixtures/agent-builder-queue.json")) {
            var cases = new ObjectMapper().readTree(input);
            for (var sample : cases.required("valid")) assertTrue(validator.valid(sample));
            for (var sample : cases.required("invalid")) assertFalse(validator.valid(sample));
            var follow = new ContractValidator("agent-builder.v1.schema.json", "follow");
            var commands = new ContractValidator("agent-builder.v1.schema.json");
            var immediate = cases.required("immediate");
            for (var sample : immediate.required("valid")) assertTrue(commands.valid(sample));
            for (var sample : immediate.required("invalid")) assertFalse(commands.valid(sample));
            for (var sample : cases.required("follow").required("valid")) {
                assertTrue(follow.valid(sample));
                assertFalse(validator.valid(sample));
                assertFalse(commands.valid(sample));
            }
            for (var sample : cases.required("follow").required("invalid")) assertFalse(follow.valid(sample));
        }
    }
}
