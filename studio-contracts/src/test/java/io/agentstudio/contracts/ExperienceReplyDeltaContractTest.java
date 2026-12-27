package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class ExperienceReplyDeltaContractTest {
    @Test
    void onlyPersistedPublicReplyDeltasPass() throws Exception {
        var contract = new ContractValidator("experience-reply-delta.v1.schema.json");
        try (var file = getClass().getResourceAsStream("/fixtures/experience-reply-delta-v1.json")) {
            var fixtures = new ObjectMapper().readTree(file);
            assertFalse(fixtures.path("valid").isEmpty());
            assertFalse(fixtures.path("invalid").isEmpty());
            for (var sample : fixtures.path("valid")) assertTrue(contract.valid(sample));
            for (var sample : fixtures.path("invalid")) assertFalse(contract.valid(sample));
            var state = new ContractValidator("experience-reply-delta.v1.schema.json", "state");
            for (var sample : fixtures.path("validStates")) assertTrue(state.valid(sample));
            for (var sample : fixtures.path("invalidStates")) assertFalse(state.valid(sample));
        }
    }
}
