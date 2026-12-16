package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ExternalAgentContractTest {
    @Test
    void permitsAnAttachmentAtTheOneMebibyteLimit() {
        var validator = new ContractValidator("external-agent.v1.schema.json");
        var input = new ObjectMapper().createObjectNode().put("input", "分析");
        input.putArray("attachments").addObject().put("name", "data.bin")
                .put("contentBase64", java.util.Base64.getEncoder().encodeToString(new byte[1 << 20]));
        assertTrue(validator.valid(input));
    }

    @Test
    void validatesSharedWireExamplesInBothTransports() throws Exception {
        String schema = "external-agent.v1.schema.json";
        try (var input = getClass().getResourceAsStream("/fixtures/external-agent-v1.json")) {
            var fixtures = new ObjectMapper().readTree(input);
            assertTrue(fixtures.has("request") && fixtures.has("jsonResult") && fixtures.has("sseEvent"));
            for (var group : fixtures.properties()) {
                String name = group.getKey();
                var validator = new ContractValidator(schema, name.equals("request") ? null : name);
                var valid = group.getValue().required("valid");
                var invalid = group.getValue().required("invalid");
                assertFalse(valid.isEmpty() || invalid.isEmpty(), name);
                for (var example : valid) assertTrue(validator.valid(example), name + " " + example);
                for (var example : invalid) assertFalse(validator.valid(example), name + " " + example);
            }
        }
    }
}
