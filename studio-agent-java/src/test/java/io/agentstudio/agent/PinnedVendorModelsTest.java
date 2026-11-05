package io.agentstudio.agent;
import static io.agentstudio.agent.ControlledVendorFrames.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.*;
import io.agentscope.core.event.*;
import io.agentscope.core.agent.RuntimeContext;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PinnedVendorModelsTest {
 @TempDir Path dir;final ObjectMapper json=new ObjectMapper();
 void verify(String adapter,String stream)throws Exception{
  var calls=new AtomicInteger();var targetSeen=new AtomicReference<String>();var body=new AtomicReference<JsonNode>();var auth=new AtomicReference<String>();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/",x->{calls.incrementAndGet();targetSeen.set(x.getRequestURI().toString());body.set(json.readTree(x.getRequestBody()));auth.set(x.getRequestHeaders().getFirst(adapter.equals("anthropic")?"x-api-key":"Authorization"));byte[] data=stream.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","text/event-stream");x.sendResponseHeaders(200,data.length);x.getResponseBody().write(data);x.close();});server.start();
  try{String target="http://127.0.0.1:"+server.getAddress().getPort()+"/frozen/operation";var pin=json.createObjectNode().put("adapter",adapter).put("baseUrl","https://unused.invalid/v1").put("requestUrl",target).put("modelName","controlled").put("credentialRef","CONTROLLED_VENDOR_KEY");var params=pin.putObject("parameters").put("temperature",0).put("top_p",0).put("max_tokens",64);if(adapter.equals("anthropic"))params.put("top_k",0);else params.put("reasoning_effort","low").put("parallel_tool_calls",false);byte[] encoded=json.writeValueAsBytes(pin);String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));Files.write(dir.resolve(digest+".json"),encoded);var model=new PinnedModelProvider(dir,Set.of(target),name->"controlled-vendor-key").create("studio:"+digest);
   var agent=io.agentscope.core.ReActAgent.builder().name("controlled").model(model).sysPrompt("Frozen system instructions").middleware(new ModelEvidenceMiddleware()).build();var events=agent.prepareRun(List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build()),RuntimeContext.empty()).stream().collectList().block(Duration.ofSeconds(10));assertNotNull(events);assertEquals(1,calls.get());assertEquals("/frozen/operation",targetSeen.get());assertEquals(adapter.equals("anthropic")?"controlled-vendor-key":"Bearer controlled-vendor-key",auth.get());assertEquals(0,body.get().path("temperature").asDouble(-1));assertTrue(body.get().toString().contains("Frozen system instructions"));assertEquals(1,events.stream().filter(e->e instanceof ModelCallEndEvent).count());assertTrue(events.stream().filter(e->e instanceof ModelCallEndEvent).map(e->ModelEvidenceMiddleware.safe(e.getMetadata()).toString()).anyMatch(s->s.contains("controlled answer")));
   if(adapter.equals("anthropic")){assertEquals(64,body.get().path("max_tokens").asInt());assertEquals(0,body.get().path("top_k").asInt(-1));}else{assertEquals("low",body.get().at("/reasoning/effort").asText());assertFalse(body.get().path("parallel_tool_calls").asBoolean(true));assertFalse(body.get().has("reasoning_effort"));assertEquals(64,body.get().path("max_output_tokens").asInt());assertFalse(body.get().path("store").asBoolean(true));assertFalse(body.get().has("max_tokens"));var end=events.stream().filter(e->e instanceof ModelCallEndEvent).findFirst().orElseThrow();var provider=ModelEvidenceMiddleware.safe(end.getMetadata()).path(ModelEvidenceMiddleware.KEY).at("/response/providerMetadata/usage");assertTrue(provider.path("collected").asBoolean());assertEquals(11,provider.at("/reported/input_tokens").asInt());assertTrue(provider.path("not_collected").toString().contains("cache_write_tokens"));}
  }finally{server.stop(0);}
 }
 @Test void officialAnthropicReactUsesPinnedMessagesProtocol()throws Exception{verify("anthropic",anthropic());}
 @Test void officialResponsesReactUsesPinnedResponsesProtocol()throws Exception{verify("openai-responses",responses());}

 io.agentscope.core.model.Model model(String adapter,String target)throws Exception{
  var pin=json.createObjectNode().put("adapter",adapter).put("baseUrl","https://unused.invalid/v1").put("requestUrl",target).put("modelName","controlled").put("credentialRef","CONTROLLED_VENDOR_KEY").put("requestTimeoutMs",1000);pin.putObject("parameters").put("temperature",0).put("max_tokens",64);byte[] data=json.writeValueAsBytes(pin);String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));Files.write(dir.resolve(digest+".json"),data);return new PinnedModelProvider(dir,Set.of(target),name->"controlled-vendor-key").create("studio:"+digest);
 }
 @Test void providerFailureAndLostSubmissionAreNotAutomaticallyReplayed()throws Exception{
  for(String adapter:List.of("anthropic","openai-responses"))for(boolean lost:List.of(false,true)){
   var calls=new AtomicInteger();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",x->{calls.incrementAndGet();x.getRequestBody().readAllBytes();if(!lost){byte[] data="{\"error\":{\"type\":\"server_error\",\"message\":\"controlled failure\"}}".getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","application/json");x.sendResponseHeaders(500,data.length);x.getResponseBody().write(data);}x.close();});server.start();
   try{var agent=io.agentscope.core.ReActAgent.builder().name("controlled").sysPrompt("Frozen").model(model(adapter,"http://127.0.0.1:"+server.getAddress().getPort()+"/fixed")).build();assertThrows(RuntimeException.class,()->agent.prepareRun(List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build()),RuntimeContext.empty()).stream().collectList().block(Duration.ofSeconds(8)));assertEquals(1,calls.get(),adapter+" lost="+lost);}finally{server.stop(0);}
  }
 }
 @Test void cancellingARealSdkStreamDoesNotResubmitOrInventATerminalUsage()throws Exception{
  for(String adapter:List.of("anthropic","openai-responses")){
   var calls=new AtomicInteger();var release=new java.util.concurrent.CountDownLatch(1);var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var threads=java.util.concurrent.Executors.newCachedThreadPool();server.setExecutor(threads);server.createContext("/",x->{calls.incrementAndGet();try{x.getRequestBody().readAllBytes();x.getResponseHeaders().set("Content-Type","text/event-stream");x.sendResponseHeaders(200,0);String first=adapter.equals("anthropic")?anthropic().split("event: content_block_stop")[0]:responses().split("event: response.output_item.done")[0];x.getResponseBody().write(first.getBytes(StandardCharsets.UTF_8));x.getResponseBody().flush();release.await(3,java.util.concurrent.TimeUnit.SECONDS);}catch(Exception ignored){}finally{x.close();}});server.start();
   try{var result=model(adapter,"http://127.0.0.1:"+server.getAddress().getPort()+"/fixed").stream(List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build()),List.of(),null).take(1).collectList().block(Duration.ofSeconds(5));assertNotNull(result);assertEquals(1,result.size());assertEquals(1,calls.get());assertTrue(result.stream().allMatch(v->v.getUsage()==null));}finally{release.countDown();server.stop(0);threads.shutdownNow();assertTrue(threads.awaitTermination(3,java.util.concurrent.TimeUnit.SECONDS));}
  }
 }
 public static final class ReadOnlyTool {
  final AtomicInteger invocations=new AtomicInteger();
  @io.agentscope.core.tool.Tool(name="lookup_order",description="Controlled read-only lookup")
  public String lookup(@io.agentscope.core.tool.ToolParam(name="orderId",description="Order ID") String orderId){assertEquals("A001",orderId);invocations.incrementAndGet();return "order A001 delivered";}
 }
 static String toolStream(String adapter){
  if(adapter.equals("anthropic"))return anthropic().replace("{\"type\":\"text\",\"text\":\"\"}","{\"type\":\"tool_use\",\"id\":\"call_controlled\",\"name\":\"lookup_order\",\"input\":{}}").replace("{\"type\":\"text_delta\",\"text\":\"controlled answer\"}","{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"orderId\\\":\\\"A001\\\"}\"}").replace("end_turn","tool_use");
  String item="{\"id\":\"fc_controlled\",\"type\":\"function_call\",\"call_id\":\"call_controlled\",\"name\":\"lookup_order\",\"arguments\":\"{\\\"orderId\\\":\\\"A001\\\"}\"}";
  return event("response.output_item.added","{\"type\":\"response.output_item.added\",\"sequence_number\":1,\"output_index\":0,\"item\":"+item+"}")+event("response.function_call_arguments.delta","{\"type\":\"response.function_call_arguments.delta\",\"sequence_number\":2,\"item_id\":\"fc_controlled\",\"output_index\":0,\"delta\":\"{\\\"orderId\\\":\\\"A001\\\"}\"}")+event("response.output_item.done","{\"type\":\"response.output_item.done\",\"sequence_number\":3,\"output_index\":0,\"item\":"+item+"}")+event("response.completed","{\"type\":\"response.completed\",\"sequence_number\":4,\"response\":{\"id\":\"resp_tool\",\"object\":\"response\",\"created_at\":1,\"status\":\"completed\",\"model\":\"controlled\",\"output\":["+item+"]}}");
 }
 @Test void officialReactSelectsAndExecutesOnlyTheRegisteredReadOnlyTool()throws Exception{
  for(String adapter:List.of("anthropic","openai-responses")){
   var calls=new AtomicInteger();var requests=new java.util.concurrent.CopyOnWriteArrayList<JsonNode>();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",x->{requests.add(json.readTree(x.getRequestBody()));int n=calls.incrementAndGet();String response=n==1?toolStream(adapter):adapter.equals("anthropic")?anthropic():responses();byte[] data=response.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","text/event-stream");x.sendResponseHeaders(200,data.length);x.getResponseBody().write(data);x.close();});server.start();
   try{var tool=new ReadOnlyTool();var toolkit=new io.agentscope.core.tool.Toolkit();toolkit.registerTool(tool);var agent=io.agentscope.core.ReActAgent.builder().name("controlled").sysPrompt("Frozen").toolkit(toolkit).model(model(adapter,"http://127.0.0.1:"+server.getAddress().getPort()+"/fixed")).middleware(new ModelEvidenceMiddleware()).build();var events=agent.prepareRun(List.of(Msg.builder().role(MsgRole.USER).textContent("lookup A001").build()),RuntimeContext.empty()).stream().collectList().block(Duration.ofSeconds(10));assertNotNull(events);assertEquals(1,tool.invocations.get(),adapter);assertEquals(2,calls.get(),adapter);assertTrue(requests.get(0).path("tools").toString().contains("lookup_order"));assertTrue(requests.get(1).toString().contains("order A001 delivered"));assertEquals(2,events.stream().filter(e->e instanceof ModelCallEndEvent).count());}finally{server.stop(0);}
  }
 }

 @Test void absentResponsesUsageRemainsUncollected()throws Exception{
  StringBuilder frames=new StringBuilder();for(String line:responses().split("\n")){if(line.startsWith("data: ")){var value=(ObjectNode)json.readTree(line.substring(6));if(value.path("type").asText().equals("response.completed"))((ObjectNode)value.path("response")).remove("usage");frames.append("data: ").append(value).append("\n");}else frames.append(line).append("\n");}frames.append("\n");var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",x->{x.getRequestBody().readAllBytes();byte[] data=frames.toString().getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","text/event-stream");x.sendResponseHeaders(200,data.length);x.getResponseBody().write(data);x.close();});server.start();
  try{var agent=io.agentscope.core.ReActAgent.builder().name("controlled").sysPrompt("Frozen").model(model("openai-responses","http://127.0.0.1:"+server.getAddress().getPort()+"/fixed")).middleware(new ModelEvidenceMiddleware()).build();var events=agent.prepareRun(List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build()),RuntimeContext.empty()).stream().collectList().block(Duration.ofSeconds(8));var end=(ModelCallEndEvent)events.stream().filter(e->e instanceof ModelCallEndEvent).findFirst().orElseThrow();assertNull(end.getUsage());var evidence=ModelEvidenceMiddleware.safe(end.getMetadata()).path(ModelEvidenceMiddleware.KEY).at("/response/providerMetadata/usage");assertFalse(evidence.path("collected").asBoolean(true));}finally{server.stop(0);}
 }

 @Test void boundedTimeoutDoesNotRepeatTheProviderRequest()throws Exception{
  for(String adapter:List.of("anthropic","openai-responses")){
   var calls=new AtomicInteger();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var threads=java.util.concurrent.Executors.newCachedThreadPool();server.setExecutor(threads);server.createContext("/",x->{calls.incrementAndGet();try{x.getRequestBody().readAllBytes();Thread.sleep(1800);x.sendResponseHeaders(200,-1);}catch(Exception ignored){}finally{x.close();}});server.start();
   try{var agent=io.agentscope.core.ReActAgent.builder().name("controlled").sysPrompt("Frozen").model(model(adapter,"http://127.0.0.1:"+server.getAddress().getPort()+"/fixed")).build();assertThrows(RuntimeException.class,()->agent.prepareRun(List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build()),RuntimeContext.empty()).stream().collectList().block(Duration.ofSeconds(5)));assertEquals(1,calls.get());}finally{server.stop(0);threads.shutdownNow();assertTrue(threads.awaitTermination(3,java.util.concurrent.TimeUnit.SECONDS));}
  }
 }
 @Test void arbitraryModelToolDefinitionsCannotBypassTheRegisteredToolkit()throws Exception{
  for(String adapter:List.of("openai","anthropic","openai-responses")){
   String target="http://127.0.0.1:1/controlled";var pin=json.createObjectNode().put("adapter",adapter).put("baseUrl",target).put("requestUrl",target).put("modelName","controlled").put("credentialRef","CONTROLLED_KEY");var parameters=pin.putObject("parameters").put("max_tokens",64);parameters.putArray("tools");byte[] data=json.writeValueAsBytes(pin);String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));Files.write(dir.resolve(hash+".json"),data);var provider=new PinnedModelProvider(dir,Set.of(target),key->"controlled-key");assertThrows(IllegalArgumentException.class,()->provider.create("studio:"+hash),adapter);
  }
 }

 void rejectTruncatedStream(String adapter)throws Exception{
  String complete=adapter.equals("anthropic")?anthropic():responses();String stream=complete.substring(0,complete.indexOf(adapter.equals("anthropic")?"event: message_stop":"event: response.completed"));var calls=new AtomicInteger();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",x->{calls.incrementAndGet();x.getRequestBody().readAllBytes();byte[] data=stream.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","text/event-stream");x.sendResponseHeaders(200,data.length);x.getResponseBody().write(data);x.close();});server.start();
  try{var model=model(adapter,"http://127.0.0.1:"+server.getAddress().getPort()+"/fixed");assertThrows(RuntimeException.class,()->model.stream(List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build()),List.of(),null).collectList().block(Duration.ofSeconds(5)));assertEquals(1,calls.get());}finally{server.stop(0);}
 }
 @Test void anthropicWithoutItsFinalProtocolEventIsUnknown()throws Exception{rejectTruncatedStream("anthropic");}
 @Test void responsesWithoutItsFinalProtocolEventIsUnknown()throws Exception{rejectTruncatedStream("openai-responses");}
}
