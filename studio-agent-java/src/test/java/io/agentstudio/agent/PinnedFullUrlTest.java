package io.agentstudio.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PinnedFullUrlTest {
 @TempDir Path directory;
 @Test void officialModelPostsToExactFrozenPathWithAuthenticationAndZeroOptions()throws Exception{
  var calls=new AtomicInteger();var path=new AtomicReference<String>();var auth=new AtomicReference<String>();var body=new AtomicReference<String>();
  var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/",x->{calls.incrementAndGet();path.set(x.getRequestURI().toString());auth.set(x.getRequestHeaders().getFirst("Authorization"));body.set(new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));byte[] result=("data: {\"id\":\"controlled\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"exact target\"},\"finish_reason\":null}]}\n\ndata: {\"id\":\"controlled\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":2,\"total_tokens\":3}}\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","text/event-stream");x.sendResponseHeaders(200,result.length);x.getResponseBody().write(result);x.close();});server.start();
  try{String target="http://127.0.0.1:"+server.getAddress().getPort()+"/custom/inference";var json=new ObjectMapper();var pin=json.createObjectNode().put("baseUrl","https://unused.invalid/v1").put("requestUrl",target).put("modelName","controlled").put("credentialRef","CONTROLLED_KEY");pin.putObject("parameters").put("temperature",0).put("top_p",0).put("top_k",0).put("reasoning_effort","low").put("parallel_tool_calls",false).put("enable_thinking",false);byte[] bytes=json.writeValueAsBytes(pin);String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));Files.write(directory.resolve(digest+".json"),bytes);
   var model=new PinnedModelProvider(directory,Set.of(target),key->"controlled-full-url-key").create("studio:"+digest);
   var values=model.stream(List.of(Msg.builder().role(MsgRole.SYSTEM).textContent("Frozen instruction").build(),Msg.builder().role(MsgRole.USER).textContent("hello").build()),List.of(),null).collectList().block(Duration.ofSeconds(8));
   assertNotNull(values);assertFalse(values.isEmpty());assertEquals(1,calls.get());assertEquals("/custom/inference",path.get());assertEquals("Bearer controlled-full-url-key",auth.get());var sent=json.readTree(body.get());assertEquals("controlled",sent.path("model").asText());assertEquals(0,sent.path("temperature").asDouble(-1));assertEquals(0,sent.path("top_p").asDouble(-1));assertEquals(0,sent.path("top_k").asInt(-1));assertEquals("low",sent.path("reasoning_effort").asText());assertFalse(sent.path("parallel_tool_calls").asBoolean(true));assertFalse(sent.path("enable_thinking").asBoolean(true));assertTrue(sent.path("messages").toString().contains("Frozen instruction"));
  }finally{server.stop(0);}
 }
 @Test void fullUrlCannotBroadenOperatorApprovalOrContainUnsafeComponents()throws Exception{
  assertThrows(Exception.class,()->PinnedModelTransport.configured("https://unused.invalid/v1","http://127.0.0.1:1/private",Set.of("http://127.0.0.1:1/v1"),Duration.ofSeconds(1),new ObjectMapper().createObjectNode()));
  for(String suffix:List.of("?token=secret","#fragment"))assertThrows(Exception.class,()->PinnedModelTransport.configured("https://unused.invalid/v1","https://models.example/custom"+suffix,Set.of(),Duration.ofSeconds(1),new ObjectMapper().createObjectNode()));
 }
}
