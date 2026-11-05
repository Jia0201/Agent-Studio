package io.agentstudio.agent;
import io.agentscope.core.model.*;
import io.agentscope.core.message.Msg;
import java.time.Duration;
import java.util.List;
import reactor.core.publisher.Flux;

/** Pin the transport attempt budget beneath the official Agent's execution loop. */
final class SingleAttemptModel implements Model {
 static final String USAGE_CONTEXT="studio.provider.usage";
 private final Model delegate;private final GenerateOptions fixed;
 SingleAttemptModel(Model delegate,Duration timeout){this.delegate=delegate;fixed=GenerateOptions.builder().executionConfig(ExecutionConfig.builder().maxAttempts(1).timeout(timeout).build()).build();}
 public Flux<ChatResponse> stream(List<Msg> messages,List<ToolSchema> tools,GenerateOptions options){return Flux.deferContextual(context -> delegate.stream(messages,tools,GenerateOptions.mergeOptions(fixed,options)).doOnNext(response->{
  if(response.getMetadata()!=null&&response.getMetadata().containsKey("studio.model_usage")&&context.hasKey(USAGE_CONTEXT)) {
   java.util.Map<String,Object> evidence=context.get(USAGE_CONTEXT);evidence.put("usage",response.getMetadata().get("studio.model_usage"));
  }
 }));}
 public String getModelName(){return delegate.getModelName();}
 public int getContextWindowSize(){return delegate.getContextWindowSize();}
 public boolean supportsNativeStructuredOutput(){return delegate.supportsNativeStructuredOutput();}
 public boolean supportsNativeStructuredOutputWithTools(){return delegate.supportsNativeStructuredOutputWithTools();}
}
