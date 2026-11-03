package io.agentstudio.contracts;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class FixedTeamContractTest {
 @Test void javaReadsSameFixedTeamCasesAsJavaScript()throws Exception{
  var mapper=new ObjectMapper();var fixture=mapper.readTree(getClass().getResourceAsStream("/fixtures/fixed-team.json"));var validator=new ContractValidator("fixed-team.v1.schema.json");
  for(var sample:fixture.path("cases")){ObjectNode value=fixture.path("base").deepCopy();value.setAll((ObjectNode)sample.path("patch"));assertEquals(sample.path("valid").asBoolean(),validator.valid(value),sample.path("name").asText());}
 }
}
