package io.agentstudio.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Same fixtures as test/agent-testing.test.mjs. Domain refinements are explicitly not wire guarantees. */
class AgentTestingContractTest {
 @Test void javaValidatesTheSamePositiveAndNegativeTestingWireExamples()throws Exception{
  var fixture=new ObjectMapper().readTree(getClass().getResourceAsStream("/fixtures/legacy-agent-testing.json"));
  for(var sample:fixture.path("validationCases")){
   var validator=new ContractValidator("legacy-agent-test-"+sample.path("schema").asText()+".schema.json");
   assertEquals(sample.path("wireValid").asBoolean(),validator.valid(sample.path("input")),sample.path("name").asText());
  }
 }
 @Test void crossFieldRefinementsAreNotFalselyClaimedAsJsonSchemaValidation()throws Exception{
  var fixture=new ObjectMapper().readTree(getClass().getResourceAsStream("/fixtures/legacy-agent-testing.json"));int domainRefinements=0;
  for(var sample:fixture.path("validationCases"))if(sample.path("wireValid").asBoolean()!=sample.path("zodValid").asBoolean()){
   domainRefinements++;assertTrue(sample.path("wireValid").asBoolean());assertFalse(sample.path("zodValid").asBoolean());assertFalse(sample.path("refinement").asText().isBlank());
   assertTrue(new ContractValidator("legacy-agent-test-suite.schema.json").valid(sample.path("input")));
  }
  assertEquals(2,domainRefinements,"Duplicate IDs and intersecting tool assertions are covered by AgentTestingApi's domain tests");
 }
}
