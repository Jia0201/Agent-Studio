package io.agentstudio.platform;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;
import static io.agentstudio.platform.Jdbc.*;

/** Frozen Agent parameter boundary, matching the retained Python adapter subsets. */
final class AgentModelParameters {
 static void validate(String adapter,JsonNode parameters){
  Set<String> keys=switch(adapter){
   case "anthropic"->Set.of("temperature","top_p","top_k","max_tokens","thinking");
   case "openai-responses"->Set.of("temperature","top_p","max_tokens","reasoning_effort","parallel_tool_calls");
   case "openai",""->Set.of("temperature","top_p","top_k","max_tokens","max_completion_tokens","reasoning_effort","thinking","enable_thinking","parallel_tool_calls");
   default->throw fail(422,"AGENT_MODEL_ADAPTER_UNSUPPORTED");
  };
  parameters.fieldNames().forEachRemaining(k->{if(!keys.contains(k))throw fail(422,"AGENT_PARAMETER_UNSUPPORTED");});
  if(adapter.equals("anthropic")&&(!parameters.path("max_tokens").isIntegralNumber()||parameters.path("max_tokens").asLong()<=0))throw fail(422,"ANTHROPIC_MAX_TOKENS_REQUIRED");
 }
}
