package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentDirectoryContractTest {
    @Test
    void validatesApplicationAndPrivateConnectionPagination() throws Exception {
        try (var input = getClass().getResourceAsStream("/fixtures/agent-directory-v1.json")) {
            var cases = new ObjectMapper().readTree(input);
            for (String name : List.of("applicationQuery", "applicationPage", "connectionQuery", "connectionPage")) {
                String schema = name.startsWith("application") ? "agent-directory" : "external-agent-connection";
                var check = new ContractValidator(schema + ".v1.schema.json", name);
                var group = cases.path(name);
                assertFalse(group.path("valid").isEmpty(), name);
                assertFalse(group.path("invalid").isEmpty(), name);
                for (var sample : group.path("valid")) assertTrue(check.valid(sample), name);
                for (var sample : group.path("invalid")) assertFalse(check.valid(sample), name);
            }
        }
    }
}
