package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class AgentStrategyContractTest {
    @Test
    void validateStrategyCasesWithJavaAndJavaScript() throws Exception {
        var mapper = new ObjectMapper();
        var contract = new ContractValidator("agent-definition.v1.schema.json");
        var definition = (ObjectNode) mapper.readTree("""
                {"schemaVersion":"agent-definition/1","name":"合成测试","entryMemberKey":"main",
                 "members":[{"key":"main","name":"主","model":null,"systemPrompt":"","parameters":{},
                  "skills":[],"mcpBindings":[],"allowTargets":["member_a"]},
                  {"key":"member_a","name":"复核","model":null,"systemPrompt":"","parameters":{},
                  "skills":[],"mcpBindings":[],"allowTargets":[]}],
                 "limits":{"maxIterations":8,"timeoutMs":120000,"maxTokens":0}}
                """);
        try (var stream = getClass().getResourceAsStream("/fixtures/agent-strategy.json")) {
            var fixture = mapper.readTree(stream);
            for (var sample : fixture.path("cases")) {
                ObjectNode value = fixture.path("base").deepCopy();
                value.setAll((ObjectNode) sample.path("patch"));
                definition.set("execution", value);
                assertEquals(sample.path("valid").asBoolean(), contract.valid(definition),
                        sample.path("name").asText());
            }
        }
    }
}
