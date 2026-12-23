package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class ContextCompactionHookContractTest {
    @Test
    void validatesWorkspaceHookAndRedactedRecords() throws Exception {
        try (var input = getClass().getResourceAsStream("/fixtures/context-compaction-hook-v1.json")) {
            var cases = new ObjectMapper().readTree(input);
            for (String name : List.of("update", "result")) {
                var validator = new ContractValidator("context-compaction-hook.v1.schema.json", name);
                var group = cases.path(name);
                assertFalse(group.path("valid").isEmpty(), name);
                assertFalse(group.path("invalid").isEmpty(), name);
                for (var sample : group.path("valid")) assertTrue(validator.valid(sample), name);
                for (var sample : group.path("invalid")) assertFalse(validator.valid(sample), name);
            }
        }
    }
}
