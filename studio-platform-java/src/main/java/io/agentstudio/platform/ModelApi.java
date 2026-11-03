package io.agentstudio.platform;
import static io.agentstudio.platform.Jdbc.*;
import com.sun.net.httpserver.HttpExchange;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Routes for legacy model playground pages, backed by the Java model domain. */
final class ModelApi implements AutoCloseable {
 final ModelConversations models;final Accounts accounts;
 ModelApi(Resources resources,Accounts accounts){this.models=new ModelConversations(resources);this.accounts=accounts;}
 static boolean owns(String path){return path.equals("/usage")||path.equals("/usage/export")||path.equals("/runs")||path.startsWith("/runs/")||path.equals("/conversations")||path.startsWith("/conversations/")||path.equals("/experiments")||path.equals("/asset-sessions")||path.startsWith("/asset-sessions/");}
 AccountApi.Result handle(HttpExchange x,Accounts.Actor a)throws Exception{
  String path=x.getRequestURI().getPath().substring(4),method=x.getRequestMethod();String[] p=path.split("/");
  if((path.equals("/usage")||path.equals("/usage/export"))&&method.equals("GET")){var report=ModelUsage.report(models,a,AccountApi.query(x.getRequestURI().getRawQuery()));return AccountApi.ok(path.endsWith("/export")?new AccountApi.Binary(ModelUsage.csv(report).getBytes(StandardCharsets.UTF_8),"text/csv; charset=utf-8"):report);}
  if(path.equals("/runs")&&method.equals("POST"))return new AccountApi.Result(202,models.submit(a,PlatformServer.body(x)));
  if(p.length>=3&&p[1].equals("runs")){String id=p[2];if(p.length==3&&method.equals("GET"))return AccountApi.ok(models.get(a,id));if(p.length==4&&p[3].equals("cancel")&&method.equals("POST"))return AccountApi.ok(models.cancel(a,id));if(p.length==4&&p[3].equals("retry")&&method.equals("POST"))return AccountApi.ok(models.retry(a,id));if(p.length==4&&p[3].equals("reconcile")&&method.equals("POST"))return AccountApi.ok(models.asyncRuns.reconcile(a,id,PlatformServer.body(x)));}
  if(path.equals("/conversations")&&method.equals("GET"))return AccountApi.ok(models.conversations(a));if(p.length==3&&p[1].equals("conversations")&&method.equals("GET"))return AccountApi.ok(models.conversation(a,p[2]));
  if(path.equals("/experiments")){if(method.equals("GET"))return AccountApi.ok(models.experiments(a));if(method.equals("POST"))return new AccountApi.Result(201,models.experiment(a,PlatformServer.body(x)));}
  if(path.equals("/asset-sessions")&&method.equals("POST"))return new AccountApi.Result(201,models.assetSession(a,PlatformServer.body(x)));if(p.length==4&&p[1].equals("asset-sessions")&&p[3].equals("assets")&&method.equals("GET"))return AccountApi.ok(models.assets(a,p[2],AccountApi.query(x.getRequestURI().getRawQuery()).get("date")));
  throw fail(404,"MODEL_ROUTE_NOT_FOUND");
 }
 void events(HttpExchange x,Accounts.Actor a,String id)throws Exception{
  var initial=models.get(a,id);var query=AccountApi.query(x.getRequestURI().getRawQuery());long after=cursor(query.getOrDefault("after","0"));String last=x.getRequestHeaders().getFirst("Last-Event-ID");if(last!=null)after=Math.max(after,cursor(last));
  var signal=models.subscribe(id);
  try {
   x.getResponseHeaders().set("Content-Type","text/event-stream; charset=utf-8");x.getResponseHeaders().set("Cache-Control","no-cache, no-transform");x.getResponseHeaders().set("X-Accel-Buffering","no");x.sendResponseHeaders(200,0);
   long lastAuthentication=0;boolean terminal=!ModelConversations.ACTIVE.contains(initial.path("status").asText());
   try(var out=x.getResponseBody()){while(!models.closed){long generation=signal.generation;
    if(System.currentTimeMillis()-lastAuthentication>=15000){var actor=accounts.authenticate(AccountApi.cookie(x,"studio_session"));if(actor==null||!actor.userId().equals(a.userId())||!actor.spaceId().equals(a.spaceId())||!actor.tenantId().equals(a.tenantId()))break;lastAuthentication=System.currentTimeMillis();}
    var batch=models.events(a,id,after);for(var e:batch){after=e.path("id").asLong();String type=e.path("type").asText();if(Set.of("succeeded","failed","cancelled","submitting_unknown","interrupted").contains(type))terminal=true;else if(Set.of("queued","submitting","submitted","running","cancel_requested","output").contains(type))terminal=false;out.write(("id: "+after+"\ndata: "+json(e)+"\n\n").getBytes(StandardCharsets.UTF_8));}out.flush();if(batch.size()==500)continue;if(terminal)break;
    synchronized(signal){if(generation==signal.generation)signal.wait(15000);}out.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));out.flush();
   }}catch(java.io.IOException ignored){/* Client disconnect does not cancel the provider request. */}
  }finally{models.unsubscribe(id,signal);x.close();}
 }
 static long cursor(String value){try{long n=Long.parseLong(value);if(n<0)throw new NumberFormatException();return n;}catch(NumberFormatException e){throw fail(400,"INVALID_EVENT_CURSOR");}}
 public void close(){models.close();}
}
