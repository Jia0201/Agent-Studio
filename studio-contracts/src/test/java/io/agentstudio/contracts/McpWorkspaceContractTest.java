package io.agentstudio.contracts;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class McpWorkspaceContractTest {
 @Test void workspaceWireMatchesSharedJavascriptExamples()throws Exception{var fixture=new ObjectMapper().readTree(getClass().getResourceAsStream("/fixtures/mcp-workspaces.json"));for(var sample:fixture.path("cases"))assertEquals(sample.path("valid").asBoolean(),new ContractValidator("mcp-workspace-"+sample.path("schema").asText()+".schema.json").valid(sample.path("input")),sample.path("name").asText());}
}
