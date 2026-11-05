package io.agentstudio.agent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.message.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Transient test main, launched by official PropertiesLauncher; never starts Spring or databases. */
public final class ModelBundleSmoke {
 public static void main(String[] args)throws Exception{
  var json=new ObjectMapper();var directory=Files.createTempDirectory(Path.of(args[0]),"bundle-pins-");var report=json.createObjectNode().put("scope","official-loader-transient-controlled-models").put("coreSource",ReActAgent.class.getProtectionDomain().getCodeSource().getLocation().toString());var models=report.putArray("models");
  try{for(String adapter:List.of("openai","anthropic","openai-responses")){
   var calls=new AtomicInteger();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);String route="/controlled/"+adapter;server.createContext("/",exchange->{calls.incrementAndGet();try{exchange.getRequestBody().readAllBytes();if(!route.equals(exchange.getRequestURI().getRawPath()))throw new IllegalStateException("Wrong target");String stream=adapter.equals("anthropic")?ControlledVendorFrames.anthropic():adapter.equals("openai-responses")?ControlledVendorFrames.responses():"data: {\"id\":\"bundle\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"controlled answer\"},\"finish_reason\":null}]}\n\ndata: {\"id\":\"bundle\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";byte[] bytes=stream.getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}finally{exchange.close();}});server.start();
   try{String target="http://127.0.0.1:"+server.getAddress().getPort()+route;var pin=json.createObjectNode().put("adapter",adapter).put("baseUrl","https://unused.invalid/v1").put("requestUrl",target).put("modelName","controlled").put("credentialRef","CONTROLLED_BUNDLE_KEY");pin.putObject("parameters").put("temperature",0).put("max_tokens",64);byte[] bytes=json.writeValueAsBytes(pin);String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));Files.write(directory.resolve(hash+".json"),bytes);var model=new PinnedModelProvider(directory,Set.of(target),key->"controlled-bundle-only").create("studio:"+hash);var agent=ReActAgent.builder().name("controlled").model(model).sysPrompt("Frozen system").middleware(new ModelEvidenceMiddleware()).build();var events=agent.prepareRun(List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build()),RuntimeContext.empty()).stream().collectList().block(Duration.ofSeconds(10));long ends=events.stream().filter(e->e instanceof ModelCallEndEvent).count();if(calls.get()!=1||ends!=1)throw new AssertionError("Unexpected retry or missing terminal event");models.addObject().put("adapter",adapter).put("requests",calls.get()).put("modelCallEnds",ends);
   }finally{server.stop(0);}
  }System.out.println(json.writeValueAsString(report));}finally{try(var files=Files.list(directory)){for(var file:files.toList())Files.delete(file);}Files.delete(directory);}
 }
}
