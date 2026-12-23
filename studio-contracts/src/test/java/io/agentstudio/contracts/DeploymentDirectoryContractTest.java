package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class DeploymentDirectoryContractTest {
    @Test
    void validatesModelQueriesAndPublicPages() throws Exception {
        try (var input = getClass().getResourceAsStream("/fixtures/deployment-directory-v1.json")) {
            var cases = new ObjectMapper().readTree(input);
            for (String name : List.of("query", "directory")) {
                var check = new ContractValidator("deployment-directory.v1.schema.json", name);
                var group = cases.path(name);
                assertFalse(group.path("valid").isEmpty(), name);
                assertFalse(group.path("invalid").isEmpty(), name);
                for (var sample : group.path("valid")) {
                    assertTrue(check.valid(sample), name);
                    for (var item : sample.path("items")) {
                        ((ObjectNode) item).put("apiKey", "not-allowed");
                        assertFalse(check.valid(sample), "credential");
                    }
                }
                for (var sample : group.path("invalid")) assertFalse(check.valid(sample), name);
            }
        }
    }
}
