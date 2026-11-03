package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** API-key-only published channel. No raw official model/tool events cross this boundary. */
final class ExternalAgentApi {
 static final Set<String> TERMINAL=Set.of("succeeded","failed","cancelled","timed_out","unknown");
 final Resources resources;final PublishedExecution execution;final AgentApiKeys keys;final Accounts accounts;
 final long streamMillis,pollMillis;final Map<String,Integer> connections=new HashMap<>();
 ExternalAgentApi(Resources resources,PublishedExecution execution,Accounts accounts){this(resources,execution,accounts,300000,2000);}
 ExternalAgentApi(Resources resources,PublishedExecution execution,Accounts accounts,long streamMillis,long pollMillis){this.resources=resources;this.execution=execution;this.accounts=accounts;this.keys=new AgentApiKeys(resources);this.streamMillis=streamMillis;this.pollMillis=pollMillis;}
 static boolean owns(String path){return path.startsWith("/agent/chat_stream/");}
 record Access(Accounts.Actor actor,String keyId){}
 Access authenticate(String authorization,String space,String app)throws Exception{
  if(authorization==null||!authorization.startsWith("Bearer "))throw fail(401,"INVALID_API_KEY");
  var scope=keys.authorize(authorization.substring(7),space,app);
  var actor=resources.db.read(c->{var context=one(c,Accounts.CONTEXT+" AND u.id=? AND s.id=?",scope.userId(),space);if(context==null||!text(context,"tenant_id").equals(scope.tenantId()))throw fail(403,"API_KEY_SCOPE_DENIED");return Accounts.actor(context,"");});return new Access(actor,scope.keyId());
 }
 JsonNode send(Access access,String app,String key,JsonNode input)throws Exception{
  fields(input,"input","sessionId");String message=required(input,"input",32768);if(key==null||!key.matches("[A-Za-zA-Z0-9._:-]{1,120}"))throw fail(400,"IDEMPOTENCY_KEY_REQUIRED");
  var actor=access.actor();String session=input.hasNonNull("sessionId")?LegacyDefinitions.uuid(input.path("sessionId").asText()):null;
  String requestKey=ConfigurationStore.hash("external:"+access.keyId()+":"+app+":"+key);
  if(session!=null){String selected=session;boolean owned=resources.db.read(c->one(c,"SELECT r.id FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.kind='external-session' AND r.deleted=FALSE AND JSON_VALUE(v.body_json,'$.keyId')=? AND JSON_VALUE(v.body_json,'$.applicationId')=? AND JSON_VALUE(v.body_json,'$.sessionId')=?",actor.tenantId(),actor.spaceId(),actor.userId(),access.keyId(),app,selected)!=null);if(!owned)throw fail(404,"SESSION_NOT_FOUND");}
  // The immutable receipt in ExecutionLinks prevents retransmitting an uncertain paid request.
  var sent=execution.send(actor,app,session,message,requestKey);
  if(session==null){String selected=sent.path("sessionId").asText();resources.db.tx(c->{resources.writeContext(c,actor);String scope=ConfigurationStore.hash("external-session:"+actor.tenantId()+":"+actor.spaceId()+":"+access.keyId());String digest=ConfigurationStore.hash(json(input));var previous=one(c,"SELECT digest FROM studio_v2_business_request WHERE actor_id=? AND scope_id=? AND request_key=?",actor.userId(),scope,requestKey);if(previous!=null){if(!text(previous,"digest").equals(digest))throw fail(409,"IDEMPOTENCY_CONFLICT");return null;}var binding=resources.save(c,actor,"external-session",null,node(Map.of("keyId",access.keyId(),"applicationId",app,"sessionId",selected)),null);update(c,"INSERT INTO studio_v2_business_request VALUES (?,?,?,?,?)",actor.userId(),scope,requestKey,digest,json(binding));return null;});}
  return sent;
 }
 synchronized void acquire(String key){int total=connections.values().stream().mapToInt(Integer::intValue).sum();if(total>=8||connections.getOrDefault(key,0)>=4)throw fail(429,"CONCURRENCY_LIMIT");connections.merge(key,1,Integer::sum);}
 synchronized void release(String key){int count=connections.getOrDefault(key,0);if(count<=1)connections.remove(key);else connections.put(key,count-1);}
 void stream(HttpExchange x)throws Exception{
  if(!x.getRequestMethod().equals("POST"))throw fail(405,"METHOD_NOT_ALLOWED");
  if(x.getRequestURI().getRawQuery()!=null)throw fail(400,"QUERY_NOT_ALLOWED");String[] p=x.getRequestURI().getPath().split("/");if(p.length!=5)throw fail(404,"ROUTE_NOT_FOUND");String space=LegacyDefinitions.uuid(p[3]),app=LegacyDefinitions.uuid(p[4]);String authorization=x.getRequestHeaders().getFirst("Authorization");var access=authenticate(authorization,space,app);
  var body=(ObjectNode)PlatformServer.body(x,65536);fields(body,"input","sessionId","after");String after=body.path("after").asText("0");ModelApi.cursor(after);String last=x.getRequestHeaders().getFirst("Last-Event-ID");if(last!=null)after=Long.toString(Math.max(ModelApi.cursor(after),ModelApi.cursor(last)));body.remove("after");
  accounts.rate("external:"+access.keyId(),30);acquire(access.keyId());
  try{
   var receipt=send(access,app,x.getRequestHeaders().getFirst("Idempotency-Key"),body);String session=receipt.path("sessionId").asText();String runId=receipt.at("/run/id").asText("");long before=receipt.at("/receipt/studio/beforeSequence").asLong(-1);
   x.getResponseHeaders().set("Content-Type","text/event-stream; charset=utf-8");x.getResponseHeaders().set("Cache-Control","no-store");x.getResponseHeaders().set("X-Accel-Buffering","no");x.sendResponseHeaders(200,0);
   try(var out=x.getResponseBody()){
    emit(out,"run.accepted",node(Map.of("sessionId",session,"accepted",true)),null);long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(streamMillis);String cursor=after;
    try{while(System.nanoTime()<deadline&&!Thread.currentThread().isInterrupted()){
     authenticate(authorization,space,app);
     if(runId.isBlank()&&before>=0)for(var run:execution.runs(access.actor(),app,session))if(run.path("startSequence").asLong()>before){runId=run.path("id").asText();break;}
     if(!runId.isBlank()){
      var page=execution.publicEvents(access.actor(),app,session,cursor,runId);for(var event:page.path("items")){String type=event.path("eventType").asText(),sequence=event.path("eventSequence").asText();if(type.equals("agent.output.completed"))emit(out,"message.completed",event.path("payload"),sequence);else if(type.equals("run.started"))emit(out,"run.started",node(Map.of("runId",runId,"sessionId",session)),sequence);}
      cursor=page.path("nextCursor").asText(cursor);var run=page.path("run");String status=run.path("status").asText();
      if(TERMINAL.contains(status)){var result=ConfigurationStore.JSON.createObjectNode().put("runId",runId).put("sessionId",session).put("status",status);if(status.equals("succeeded"))result.put("text",run.at("/result/text").asText(""));else result.put("code","RUN_"+status.toUpperCase(Locale.ROOT)).put("message","运行未成功，请在平台查看记录");emit(out,status.equals("succeeded")?"run.completed":"run.failed",result,cursor);return;}
      emit(out,"run.progress",node(Map.of("runId",runId,"sessionId",session,"status",status)),cursor);
     }else emit(out,"run.pending",node(Map.of("sessionId",session,"message","已接收，等待执行服务创建运行")),cursor);
     Thread.sleep(pollMillis);
    }
    emit(out,"run.pending",node(Map.of("sessionId",session,"message","使用原正文、原幂等键和最新游标重连；执行未被重复提交")),cursor);
    }catch(java.io.IOException disconnected){/* A disconnected stream never cancels or repeats a paid turn. */}
     catch(InterruptedException stopped){Thread.currentThread().interrupt();}
     catch(Exception unavailable){try{emit(out,"stream.error",node(Map.of("code","STREAM_UNAVAILABLE","message","连接中断，请核对授权后使用原幂等键重连")),null);}catch(java.io.IOException ignored){}}
   }
  }finally{release(access.keyId());}
 }
 static void emit(java.io.OutputStream out,String event,JsonNode body,String id)throws java.io.IOException {String data=(id==null?"":"id: "+id+"\n")+"event: "+event+"\ndata: "+body+"\n\n";out.write(data.getBytes(StandardCharsets.UTF_8));out.flush();}
}
