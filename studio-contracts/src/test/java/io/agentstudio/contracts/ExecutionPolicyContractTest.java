package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ExecutionPolicyContractTest {
    @Test void acceptsTheExecutionPolicyWithOrWithoutTheCompleteLegacyRoleGroup() {
        var policy = new ObjectMapper().createObjectNode().put("version", 1).put("entryMemberKey", "main")
                .put("collaboration", "supervisor").put("mode", "plan").put("timeoutMs", 90000).put("steps", 4);
        var validator = new ContractValidator("model-roles.v1.schema.json");
        assertTrue(validator.valid(policy));
        assertFalse(validator.valid(policy.deepCopy().put("steps", 17)));
        String ref = "studio:" + "b".repeat(64);
        assertFalse(validator.valid(policy.deepCopy().put("decisionModel", ref)));
        assertFalse(validator.valid(policy.deepCopy().put("orchestrationModel", ref).put("decisionType", "llm")));
        assertTrue(validator.valid(policy.put("decisionModel", ref).put("orchestrationModel", ref).put("decisionType", "llm")));
        assertFalse(validator.valid(policy.put("decisionModel", "bad")));
    }
}
