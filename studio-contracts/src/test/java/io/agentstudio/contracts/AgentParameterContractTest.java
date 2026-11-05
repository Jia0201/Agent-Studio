package io.agentstudio.contracts;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class AgentParameterContractTest {
 @Test void sameFrozenParameterCasesAsNode()throws Exception{
  var fixture=new ObjectMapper().readTree(getClass().getResourceAsStream("/fixtures/agent-model-parameters.json"));var validator=new ContractValidator("agent-definition.v1.schema.json");
  for(var example:fixture.path("cases")){ObjectNode value=fixture.path("base").deepCopy();((ObjectNode)value.path("members").get(0)).set("parameters",example.path("parameters"));assertEquals(example.path("valid").asBoolean(),validator.valid(value),example.path("name").asText());}
 }
}
