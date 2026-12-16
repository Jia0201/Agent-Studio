package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;

class AgentPythonContractTest {
    @Test
    void validatesApprovalPreview() throws Exception {
        var validator = new ContractValidator("agent-python-execution.v1.schema.json", "preview");
        try (var input = getClass().getResourceAsStream("/fixtures/agent-python-execution.json")) {
            var examples = new ObjectMapper().readTree(input);
            var view = (ObjectNode) examples.required("preview");
            assertTrue(validator.valid(view));
            for (var override : examples.required("invalidPreviews"))
                assertFalse(validator.valid(view.deepCopy().setAll((ObjectNode) override)));
        }
    }

    @Test
    void validatesTheSameExecutionRequestsAsTheNodeContractSuite() throws Exception {
        var validator = new ContractValidator("agent-python-execution.v1.schema.json");
        try (var input = getClass().getResourceAsStream("/fixtures/agent-python-execution.json")) {
            var examples = new ObjectMapper().readTree(input);
            var request = (ObjectNode) examples.required("valid");
            assertTrue(validator.valid(request));
            var approved = request.deepCopy().put("approvalId", "30000000-0000-4000-8000-000000000005");
            assertTrue(validator.valid(approved));
            assertFalse(validator.valid(approved.put("approvalId", "invalid")));
            var overrides = examples.required("invalidOverrides");
            assertFalse(overrides.isEmpty());
            for (var override : overrides) {
                var invalid = request.deepCopy().setAll((ObjectNode) override);
                assertFalse(validator.valid(invalid), override.fieldNames().next());
            }
            request.fieldNames().forEachRemaining(field -> {
                var invalid = request.deepCopy();
                invalid.remove(field);
                assertEquals(field.equals("approvalId"), validator.valid(invalid), field);
            });
        }
    }
}
