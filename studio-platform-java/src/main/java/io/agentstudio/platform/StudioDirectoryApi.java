package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpExchange;
import java.util.*;
import java.util.concurrent.*;

/** Read-only scoped directory. Official events remain the only source of Agent run outcomes. */
final class StudioDirectoryApi implements AutoCloseable {
 @FunctionalInterface interface EventReader {JsonNode read(Accounts.Actor actor,String sessionId)throws Exception;}
 static final int SESSION_LIMIT=12;
 final Jdbc db;final EventReader events;final long budgetMillis;
 record Scope(String tenant,String space,String user){}
 static final class CachedRuns {final CompletableFuture<ObjectNode> pending=new CompletableFuture<>();long expiresAt;}
 final LinkedHashMap<Scope,CachedRuns> cache=new LinkedHashMap<>(16,.75f,true);
 static final int CACHE_LIMIT=128;
 final ThreadPoolExecutor readers=new ThreadPoolExecutor(0,4,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(24),r->{var t=new Thread(r,"studio-directory-evidence");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
 StudioDirectoryApi(Resources resources,ConfigurationStore store,ExecutionLinks execution){this(resources.db,(a,s)->execution.runtimeEvents(a.principal(),s,"0"),3000);}
 StudioDirectoryApi(Jdbc db,EventReader events,long budgetMillis){this.db=db;this.events=events;this.budgetMillis=budgetMillis;readers.setCorePoolSize(4);readers.allowCoreThreadTimeOut(true);}
 AccountApi.Result handle(HttpExchange x,Accounts.Actor actor)throws Exception{
  if(!x.getRequestMethod().equals("GET"))return null;
  return switch(x.getRequestURI().getPath()){
   case "/api/studio/overview"->AccountApi.ok("activity".equals(AccountApi.query(x.getRequestURI().getRawQuery()).get("section"))?cachedRuns(actor):overview(actor));
   case "/api/studio/gallery"->AccountApi.ok(gallery(actor));
   default->null;
  };
 }
 Object homeTotals(WorkspaceDirectory.Scope scope)throws Exception{
  return db.read(c->{
   long now=System.currentTimeMillis();
   var args=new ArrayList<Object>();String authority=scope.authority(args,now);
   // Aggregate each collection independently, so a page with many cards and agents stays linear.
   String apps="SELECT sc.last_seen,'applications' AS part,COUNT(g.agent_id) AS total,COUNT(p.id) AS published,"
       +"COUNT(CASE WHEN g.agent_id IS NOT NULL AND (p.id IS NULL OR p.configuration_revision<>g.current_revision) THEN 1 END) AS pending"
       +" FROM ("+authority+") sc LEFT JOIN studio_v2_agent g ON g.tenant_id=sc.tenant_id AND g.workspace_id=sc.space_id AND g.created_by=sc.user_id"
       +" LEFT JOIN studio_v2_agent_deployment d ON d.tenant_id=g.tenant_id AND d.space_id=g.workspace_id AND d.agent_id=g.agent_id AND d.user_id=g.created_by"
       +" LEFT JOIN studio_v2_agent_publication p ON p.id=d.release_id AND p.tenant_id=d.tenant_id AND p.space_id=d.space_id AND p.user_id=d.user_id AND p.agent_id=g.agent_id GROUP BY sc.last_seen";
   String cards="SELECT sc.last_seen,'cards' AS part,COUNT(r.id) AS total,"
       +"COUNT(NULLIF(NULLIF(JSON_VALUE(v.body_json,'$.publishedVersionId'),''),'null')) AS published,0 AS pending"
       +" FROM ("+scope.authority(args,now)+") sc LEFT JOIN (studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision)"
       +" ON r.tenant_id=sc.tenant_id AND r.space_id=sc.space_id AND r.owner_id=sc.user_id AND r.kind='result-card' AND r.deleted=FALSE GROUP BY sc.last_seen";
   var records=rows(c,apps+" UNION ALL "+cards,args.toArray());
   scope.verify(c,records,now);
   var result=ConfigurationStore.JSON.createObjectNode();
   for(var row:records){
    String part=text(row,"part");
    var counts=result.putObject(part).put("total",number(row,"total")).put("published",number(row,"published"));
    if(part.equals("applications"))counts.put("draft",number(row,"pending"));
   }
   return result;
  });
 }
 Object overview(Accounts.Actor a)throws Exception{
  var result=ConfigurationStore.JSON.createObjectNode();
  var totals=db.read(c->one(c,"SELECT COUNT(*) AS total, COALESCE(SUM(CASE WHEN p.id IS NOT NULL THEN 1 ELSE 0 END),0) AS published, COALESCE(SUM(CASE WHEN p.id IS NULL OR p.configuration_revision<>g.current_revision THEN 1 ELSE 0 END),0) AS pending FROM studio_v2_agent g LEFT JOIN studio_v2_agent_deployment d ON d.tenant_id=g.tenant_id AND d.space_id=g.workspace_id AND d.agent_id=g.agent_id AND d.user_id=g.created_by LEFT JOIN studio_v2_agent_publication p ON p.id=d.release_id AND p.tenant_id=d.tenant_id AND p.space_id=d.space_id AND p.user_id=d.user_id AND p.agent_id=g.agent_id WHERE g.tenant_id=? AND g.workspace_id=? AND g.created_by=?",a.tenantId(),a.spaceId(),a.userId()));
  result.putObject("applications").put("total",number(totals,"total")).put("draft",number(totals,"pending")).put("published",number(totals,"published"));
  var resources=result.putObject("resources").put("skill",0).put("mcp",0).put("memory",0);
  for(var row:db.read(c->rows(c,"SELECT JSON_VALUE(v.body_json,'$.type') AS resource_type,COUNT(*) AS total FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.kind='agent-resource' AND r.deleted=FALSE GROUP BY JSON_VALUE(v.body_json,'$.type')",a.tenantId(),a.spaceId(),a.userId())))if(Set.of("skill","mcp","memory").contains(text(row,"resource_type")))resources.put(text(row,"resource_type"),number(row,"total"));
  var templates=result.putArray("templates");
  for(var row:db.read(c->rows(c,"SELECT r.id,v.body_json FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.kind='application-template' AND r.deleted=FALSE ORDER BY r.created_at DESC LIMIT 100",a.tenantId(),a.spaceId(),a.userId()))){var template=ConfigurationStore.JSON.readTree(text(row,"body_json"));templates.addObject().put("id",text(row,"id")).put("name",template.path("name").asText()).put("description",template.path("description").asText(""));}
  result.put("templatesStatus","resource-directory");result.setAll(cachedRuns(a));return result;
 }
 Object gallery(Accounts.Actor a)throws Exception{
  // Read the release's immutable definition, never the current editing revision.
  var records=db.read(c->rows(c,"SELECT g.agent_id,p.id AS release_id,p.application_version_id,d.id AS deployment_id,p.version_number,v.definition_json FROM studio_v2_agent g JOIN studio_v2_agent_deployment d ON d.tenant_id=g.tenant_id AND d.space_id=g.workspace_id AND d.agent_id=g.agent_id AND d.user_id=g.created_by JOIN studio_v2_agent_publication p ON p.id=d.release_id AND p.tenant_id=d.tenant_id AND p.space_id=d.space_id AND p.user_id=d.user_id AND p.agent_id=g.agent_id JOIN studio_v2_agent_revision v ON v.tenant_id=g.tenant_id AND v.workspace_id=g.workspace_id AND v.agent_id=g.agent_id AND v.revision=p.configuration_revision AND v.created_by=g.created_by WHERE g.tenant_id=? AND g.workspace_id=? AND g.created_by=? ORDER BY d.updated_at DESC,g.agent_id",a.tenantId(),a.spaceId(),a.userId()));
  var response=ConfigurationStore.JSON.createObjectNode();var items=response.putArray("items");for(var row:records){var definition=ConfigurationStore.JSON.readTree(text(row,"definition_json"));var item=items.addObject().put("id",text(row,"agent_id")).put("name",definition.path("name").asText()).put("goal",definition.at("/presentation/goal").asText("")).put("applicationVersionId",text(row,"application_version_id")).put("releaseId",text(row,"release_id")).put("deploymentId",text(row,"deployment_id")).put("version",number(row,"version_number")).put("memberCount",definition.path("members").size());var icon=definition.at("/presentation/icon");if(!icon.isMissingNode()&&!icon.isNull())item.set("icon",icon);}
  response.putNull("nextCursor");return response;
 }
 ObjectNode cachedRuns(Accounts.Actor a)throws Exception{
  var scope=new Scope(a.tenantId(),a.spaceId(),a.userId());CachedRuns item;boolean leader=false;
  synchronized(cache){
   item=cache.get(scope);if(item!=null&&item.pending.isDone()&&item.expiresAt<=System.nanoTime()){cache.remove(scope);item=null;}
   if(item==null){
    if(cache.size()>=CACHE_LIMIT){var iterator=cache.entrySet().iterator();while(iterator.hasNext()){var entry=iterator.next();if(entry.getValue().pending.isDone()){iterator.remove();break;}}}
    if(cache.size()>=CACHE_LIMIT)return unavailableRuns("官方运行记录读取繁忙，请稍后刷新。");
    item=new CachedRuns();cache.put(scope,item);leader=true;
   }
  }
  if(leader){ObjectNode snapshot=ConfigurationStore.JSON.createObjectNode();try{recentRuns(a,snapshot);}catch(Exception unavailable){snapshot=unavailableRuns("官方运行记录未能读取，请刷新重试。");}snapshot.put("recentRunsObservedAt",java.time.Instant.now().toString());long ttl=snapshot.has("recentRunsError")?2000:5000;snapshot.put("recentRunsCacheTtlMs",ttl);synchronized(cache){item.expiresAt=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(ttl);}item.pending.complete(snapshot);}
  try{return item.pending.get(budgetMillis+1000,TimeUnit.MILLISECONDS).deepCopy();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();return unavailableRuns("官方运行记录读取已中断，请刷新重试。");}catch(ExecutionException|TimeoutException unavailable){return unavailableRuns("官方运行记录读取尚未完成，请刷新重试。");}
 }
 static ObjectNode unavailableRuns(String message){var result=ConfigurationStore.JSON.createObjectNode();result.putArray("recentRuns");result.put("recentRunsError",message);result.putObject("recentRunsScope").put("sessionLimit",SESSION_LIMIT).put("complete",false).put("basis","latest-created-sessions");return result;}
 void recentRuns(Accounts.Actor a,ObjectNode result)throws Exception{
  var sessions=db.read(c->rows(c,"SELECT s.session_id,s.agent_id,s.configuration_revision,v.definition_json FROM studio_v2_session_link s JOIN studio_v2_agent g ON g.tenant_id=s.tenant_id AND g.workspace_id=s.workspace_id AND g.agent_id=s.agent_id AND g.created_by=s.user_id JOIN studio_v2_agent_revision v ON v.tenant_id=s.tenant_id AND v.workspace_id=s.workspace_id AND v.agent_id=s.agent_id AND v.revision=s.configuration_revision AND v.created_by=s.user_id WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=? AND s.official_session_id IS NOT NULL ORDER BY s.created_at DESC,s.session_id LIMIT 12",a.tenantId(),a.spaceId(),a.userId()));
  var pending=new ArrayList<Future<ArrayNode>>();var actual=new ArrayList<JsonNode>();int completed=0;boolean error=false;long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(budgetMillis);
  try{
   for(var session:sessions)try{pending.add(readers.submit(()->{var raw=events.read(a,text(session,"session_id"));if(raw==null||!raw.isArray())throw fail(502,"OFFICIAL_EVENTS_INVALID");var configuration=ConfigurationStore.JSON.createObjectNode().put("id",text(session,"agent_id"));configuration.set("definition",ConfigurationStore.JSON.readTree(text(session,"definition_json")));var link=ConfigurationStore.JSON.createObjectNode().put("id",text(session,"session_id"));var runs=LegacyExecutionProjection.runs(link,configuration,raw);for(var run:runs)((ObjectNode)run).put("applicationId",text(session,"agent_id")).put("applicationName",configuration.at("/definition/name").asText());return runs;}));}catch(RejectedExecutionException busy){error=true;}
   // A single request budget, not one timeout per session. Already-complete results survive slow peers.
   for(var future:pending){try{long remaining=end-System.nanoTime();ArrayNode rows=future.isDone()?future.get():future.get(Math.max(1,remaining),TimeUnit.NANOSECONDS);rows.forEach(actual::add);completed++;}catch(InterruptedException interrupted){Thread.currentThread().interrupt();error=true;break;}catch(ExecutionException|TimeoutException|CancellationException unavailable){error=true;}}
  }finally{for(var future:pending)if(!future.isDone())future.cancel(true);readers.purge();}
  actual.sort(Comparator.comparing((JsonNode run)->run.path("createdAt").asText()).reversed().thenComparing(run->run.path("id").asText()));var list=result.putArray("recentRuns");actual.stream().limit(12).forEach(list::add);result.putObject("recentRunsScope").put("sessionLimit",SESSION_LIMIT).put("selectedSessions",sessions.size()).put("readSessions",completed).put("complete",!error).put("basis","latest-created-sessions");if(error)result.put("recentRunsError","部分官方运行记录未能读取，请刷新重试；当前记录与数量不代表完整结果。");
 }
 @Override public void close(){readers.shutdownNow();synchronized(cache){cache.clear();}}
}
