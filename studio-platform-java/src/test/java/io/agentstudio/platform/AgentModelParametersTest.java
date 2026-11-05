package io.agentstudio.platform;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class AgentModelParametersTest {
 @Test void matchesTheRetainedProtocolSubsetsWithoutDroppingValues()throws Exception{
  var json=ConfigurationStore.JSON;AgentModelParameters.validate("openai",json.readTree("{\"temperature\":0,\"top_k\":0,\"parallel_tool_calls\":false,\"enable_thinking\":false}"));AgentModelParameters.validate("openai-responses",json.readTree("{\"temperature\":0,\"max_tokens\":32,\"reasoning_effort\":\"low\",\"parallel_tool_calls\":false}"));AgentModelParameters.validate("anthropic",json.readTree("{\"max_tokens\":32,\"top_k\":0}"));
  assertEquals("ANTHROPIC_MAX_TOKENS_REQUIRED",assertThrows(ConfigurationStore.Failure.class,()->AgentModelParameters.validate("anthropic",json.readTree("{}"))).getMessage());assertThrows(ConfigurationStore.Failure.class,()->AgentModelParameters.validate("anthropic",json.readTree("{\"max_tokens\":0}")));assertThrows(ConfigurationStore.Failure.class,()->AgentModelParameters.validate("openai-responses",json.readTree("{\"top_k\":0}")));assertThrows(ConfigurationStore.Failure.class,()->AgentModelParameters.validate("openai",json.readTree("{\"tools\":[]}")));
 }
}
