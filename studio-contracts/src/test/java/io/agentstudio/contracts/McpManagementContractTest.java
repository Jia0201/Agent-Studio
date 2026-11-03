package io.agentstudio.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class McpManagementContractTest {
 @Test void managementIdentityAndCallsUseSameJavaAndJavascriptFixtures()throws Exception{
  var examples=new ObjectMapper().readTree(getClass().getResourceAsStream("/fixtures/mcp-management.json"));
  for(var sample:examples.path("cases"))assertEquals(sample.path("valid").asBoolean(),new ContractValidator("mcp-management-"+sample.path("schema").asText()+".v1.schema.json").valid(sample.path("input")),sample.path("name").asText());
 }
}
