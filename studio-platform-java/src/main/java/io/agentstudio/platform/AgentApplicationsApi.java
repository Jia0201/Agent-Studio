package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpExchange;
import java.util.*;

/** Existing Agent workbench HTTP contract backed by Java configurations and official execution. */
final class AgentApplicationsApi {
 final ConfigurationStore store;final Resources resources;final LegacyDefinitions definitions;final ExecutionLinks execution;final LegacyExecutionProjection projection;
 AgentApplicationsApi(ConfigurationStore store,Resources resources,ExecutionLinks execution){this.store=store;this.resources=resources;this.definitions=new LegacyDefinitions(resources);this.execution=execution;this.projection=execution==null?null:new LegacyExecutionProjection(resources.db,store,execution);}
 AccountApi.Result handle(HttpExchange x,Accounts.Actor actor)throws Exception{
  String path=x.getRequestURI().getPath().substring(4),method=x.getRequestMethod();String[] p=path.split("/");var query=AccountApi.query(x.getRequestURI().getRawQuery());
  if(path.equals("/agent-applications")){
   if(method.equals("GET"))return AccountApi.ok(list(actor,query));
   if(method.equals("POST"))return new AccountApi.Result(201,create(actor,PlatformServer.body(x),x.getRequestHeaders().getFirst("Idempotency-Key")));
  }
  if(p.length>=3&&p[1].equals("agent-applications")){
   String id=LegacyDefinitions.uuid(p[2]);
   if(p.length==3&&method.equals("GET"))return AccountApi.ok(detail(actor,store.get(actor.principal(),id,null)));
   if(p.length==4&&p[3].equals("draft")&&method.equals("PATCH")){long revision=revision(x.getRequestHeaders().getFirst("If-Match"));return AccountApi.ok(save(actor,id,revision,PlatformServer.body(x)));}
   if(p.length==4&&p[3].equals("compile")&&method.equals("POST")){var body=PlatformServer.body(x);fields(body,"expectedRevision");long revision=revision(body.path("expectedRevision").asText());var saved=store.get(actor.principal(),id,null);if(saved.path("revision").asLong()!=revision)throw fail(409,"REVISION_CONFLICT");if(execution==null)throw fail(503,"AGENT_RUNTIME_UNAVAILABLE");execution.validate(actor.principal(),saved);return AccountApi.ok(Map.of("versionId",versionId(saved),"version",revision,"sourceDraftRevision",revision));}
   if(p.length==4&&p[3].equals("runs")&&method.equals("GET")){runtime();store.get(actor.principal(),id,null);return AccountApi.ok(Map.of("items",projection.list(actor,id,query.get("sessionId"))));}
   if(p.length==4&&Set.of("versions","releases").contains(p[3])&&method.equals("GET")){store.get(actor.principal(),id,null);throw fail(501,"AGENT_PUBLICATION_NOT_MIGRATED");}
  }
  if(path.equals("/agent-runs")&&method.equals("POST")){
   runtime();var body=PlatformServer.body(x);fields(body,"applicationVersionId","sessionId","input");String key=x.getRequestHeaders().getFirst("Idempotency-Key");if(key==null||!key.matches("[A-Za-z0-9_-]{1,64}"))throw fail(400,"IDEMPOTENCY_KEY_REQUIRED");var saved=version(actor,required(body,"applicationVersionId",64));String agentId=saved.path("id").asText(),sessionId;
   if(body.hasNonNull("sessionId")){sessionId=LegacyDefinitions.uuid(body.path("sessionId").asText());var session=execution.session(actor.principal(),sessionId);if(!session.path("agentId").asText().equals(agentId))throw fail(409,"SESSION_AGENT_MISMATCH");if(session.path("configurationRevision").asLong()!=saved.path("revision").asLong())throw fail(409,"SESSION_CONFIGURATION_CHANGED");}
   else sessionId=execution.createSession(actor.principal(),agentId,saved.path("revision").asLong(),key).path("id").asText();
   var receipt=execution.send(actor.principal(),sessionId,key,required(body,"input",32768));
   var response=ConfigurationStore.JSON.createObjectNode().put("accepted",true).put("sessionId",sessionId);response.set("receipt",receipt);response.putNull("run");
   // An accepted turn is not yet a Run. Return no invented Run while the official scheduler admits it.
   long after=receipt.path("studio").path("beforeSequence").asLong(-1);if(after>=0){var runs=projection.sessionRuns(actor,sessionId);for(var run:runs)if(run.path("startSequence").asLong() > after){response.set("run",run);break;}}
   return new AccountApi.Result(202,response);
  }
  if(p.length>=3&&p[1].equals("agent-runs")){
   runtime();String runId=LegacyDefinitions.uuid(p[2]);var located=projection.locate(actor,query.get("sessionId"),runId,query.get("attemptId"));String sessionId=located.path("sessionId").asText();
   if(p.length==3&&method.equals("GET"))return AccountApi.ok(Map.of("run",located));
   if(p.length==4&&p[3].equals("events")&&method.equals("GET"))return AccountApi.ok(projection.events(actor,sessionId,runId,query.getOrDefault("after","0")));
   if(p.length==4&&p[3].equals("cancel")&&method.equals("POST")){projection.run(actor,sessionId,runId);return AccountApi.ok(execution.cancel(actor.principal(),sessionId,runId));}
  }
  if(p.length>=3&&p[1].equals("agent-attempts")&&method.equals("GET")){
   runtime();String attemptId=LegacyDefinitions.uuid(p[2]);var located=projection.locate(actor,query.get("sessionId"),null,attemptId);
   if(p.length==3)return AccountApi.ok(Map.of("run",located));
   if(p.length==4&&p[3].equals("events"))return AccountApi.ok(projection.events(actor,located.path("sessionId").asText(),located.path("id").asText(),query.getOrDefault("after","0")));
  }
  return null;
 }
 void runtime(){if(projection==null)throw fail(503,"AGENT_RUNTIME_UNAVAILABLE");}
 JsonNode create(Accounts.Actor actor,JsonNode body,String key)throws Exception{
  if(key==null||!key.matches("[A-Za-z0-9_-]{1,64}"))throw fail(400,"IDEMPOTENCY_KEY_REQUIRED");var existing=replay(actor,key,body);if(existing!=null)return detail(actor,existing);
  var legacy=definitions.initial(body);String name=required(body,"name",80);String goal=body.path("goal").asText("");var canonical=definitions.canonical(actor,name,goal,legacy,LegacyDefinitions.versionId(actor,key,body));return detail(actor,store.save(actor.principal(),null,null,key,canonical));
 }
 JsonNode save(Accounts.Actor actor,String id,long revision,JsonNode body)throws Exception{
  fields(body,"definition","applicationName");String key=ConfigurationStore.hash(id+":"+revision+":"+body.toString());var existing=replay(actor,key,body);if(existing!=null)return detail(actor,existing);var current=store.get(actor.principal(),id,null);if(current.path("revision").asLong()!=revision)throw fail(409,"REVISION_CONFLICT");String name=body.has("applicationName")?required(body,"applicationName",80):current.path("definition").path("name").asText();var canonical=definitions.canonical(actor,name,current.at("/definition/presentation/goal").asText(""),body.path("definition"),LegacyDefinitions.versionId(actor,key,body));return detail(actor,store.save(actor.principal(),id,revision,key,canonical));
 }
 Object list(Accounts.Actor actor,Map<String,String> query)throws Exception{return list(WorkspaceDirectory.Scope.member(actor),query,false);}
 Object list(WorkspaceDirectory.Scope directory,Map<String,String> query,boolean includePublication)throws Exception{
  int limit;try{limit=Integer.parseInt(query.getOrDefault("limit","30"));}catch(NumberFormatException e){throw fail(400,"INVALID_LIMIT");}if(limit<1||limit>100)throw fail(400,"INVALID_LIMIT");
  String search=query.getOrDefault("search","").toLowerCase(Locale.ROOT);if(search.length()>120)throw fail(400,"INVALID_SEARCH");String source=query.getOrDefault("source","");if(!Set.of("","native","imported","external").contains(source))throw fail(400,"INVALID_SOURCE");
  var args=new ArrayList<Object>();
  long now=System.currentTimeMillis();
  String authority=directory.authority(args,now);
  StringBuilder where=new StringBuilder(" ON a.tenant_id=sc.tenant_id AND a.workspace_id=sc.space_id AND a.created_by=sc.user_id");
  if(!source.isEmpty()&&!source.equals("native"))where.append(" AND 1=0");
  if(!search.isEmpty()){where.append(" AND LOWER(JSON_VALUE(r.definition_json,'$.name')) LIKE ? ESCAPE '!'");args.add("%"+search.replace("!","!!").replace("%","!%").replace("_","!_")+"%");}
  String cursor=query.getOrDefault("cursor","");String cursorScope=null;if(!cursor.isEmpty()){
   JsonNode value;try{if(cursor.length()>2000)throw new IllegalArgumentException();value=ConfigurationStore.JSON.readTree(Base64.getUrlDecoder().decode(cursor));}catch(Exception e){throw fail(400,"INVALID_PAGE_CURSOR");}
   if(!value.path("scope").isTextual()||!value.path("time").isTextual())throw fail(400,"INVALID_PAGE_CURSOR");cursorScope=value.path("scope").asText();String id=LegacyDefinitions.uuid(value.path("id").asText());where.append(" AND (r.created_at<? OR (r.created_at=? AND r.agent_id<?))");args.add(value.path("time").asText());args.add(value.path("time").asText());args.add(id);
  }
  String select="SELECT sc.last_seen,sc.tenant_id AS principal_tenant,sc.space_id AS principal_space,sc.user_id AS principal_user,r.*";
  String joins="";
  if(includePublication){
   select+=", (SELECT MAX(pub.version_number) FROM studio_v2_agent_publication pub WHERE pub.tenant_id=a.tenant_id AND pub.space_id=a.workspace_id AND pub.user_id=a.created_by AND pub.agent_id=a.agent_id) AS latest_version,"
        +"d.id AS deployment_id,d.revision AS pointer_revision,d.release_id,d.previous_release_id,p.version_number AS published_version,p.configuration_revision";
   joins=" LEFT JOIN studio_v2_agent_deployment d ON d.tenant_id=a.tenant_id AND d.space_id=a.workspace_id AND d.user_id=a.created_by AND d.agent_id=a.agent_id"
       +" LEFT JOIN studio_v2_agent_publication p ON p.id=d.release_id AND p.tenant_id=d.tenant_id AND p.space_id=d.space_id AND p.user_id=d.user_id AND p.agent_id=d.agent_id";
  }
  String sql=select+" FROM ("+authority+") sc LEFT JOIN (studio_v2_agent a JOIN studio_v2_agent_revision r ON a.agent_id=r.agent_id AND a.tenant_id=r.tenant_id AND a.workspace_id=r.workspace_id AND a.current_revision=r.revision)"
      +where+joins+" ORDER BY r.created_at DESC,r.agent_id DESC LIMIT ?";
  args.add(limit+1);
  var records=resources.db.read(c->{
   var rows=rows(c,sql,args.toArray());
   if(directory.sessionHash()!=null)directory.verify(c,rows,now);
   return rows;
  });
  String scope;
  if(records.isEmpty()){
   var actor=directory.actor();scope=ConfigurationStore.hash(actor.tenantId()+"/"+actor.spaceId()+"/"+actor.userId()+"/"+search+"/"+source);
  }else{
   var owner=records.get(0);
   scope=ConfigurationStore.hash(text(owner,"principal_tenant")+"/"+text(owner,"principal_space")+"/"+text(owner,"principal_user")+"/"+search+"/"+source);
  }
  if(cursorScope!=null&&!scope.equals(cursorScope))throw fail(400,"INVALID_PAGE_CURSOR");
  var items=ConfigurationStore.JSON.createArrayNode();
  for(int i=0;i<Math.min(limit,records.size());i++){
   var row=records.get(i);if(row.get("agent_id")==null)continue;
   var item=summary(saved(row));if(includePublication)AgentPublications.applySummary(item,row);items.add(item);
  }
  var result=ConfigurationStore.JSON.createObjectNode();result.set("items",items);result.putNull("nextCursor");if(records.size()>limit){var last=records.get(limit-1);result.put("nextCursor",Base64.getUrlEncoder().withoutPadding().encodeToString(json(Map.of("scope",scope,"time",text(last,"created_at"),"id",text(last,"agent_id"))).getBytes(java.nio.charset.StandardCharsets.UTF_8)));}return result;
 }
 JsonNode detail(Accounts.Actor actor,JsonNode saved)throws Exception{var result=ConfigurationStore.JSON.createObjectNode();result.set("application",summary(saved));var draft=result.putObject("draft").put("applicationId",saved.path("id").asText()).put("revision",saved.path("revision").asLong()).put("schemaVersion","agent-contract/0.1.0").put("definitionHash",saved.path("contentSha256").asText()).put("updatedAt",saved.path("createdAt").asText());draft.set("definition",definitions.workbench(actor,saved.path("definition")));return result;}
 JsonNode replay(Accounts.Actor a,String key,JsonNode input)throws Exception {var row=resources.db.read(c->one(c,"SELECT response_json FROM studio_v2_request WHERE tenant_id=? AND workspace_id=? AND user_id=? AND request_key=?",a.tenantId(),a.spaceId(),a.userId(),key));if(row==null)return null;var saved=ConfigurationStore.JSON.readTree(text(row,"response_json"));if(!saved.at("/definition/presentation/versionId").asText().equals(LegacyDefinitions.versionId(a,key,input)))throw fail(409,"IDEMPOTENCY_CONFLICT");return saved;}
 static ObjectNode summary(JsonNode saved){var d=saved.path("definition");var p=d.path("presentation");var summary=ConfigurationStore.JSON.createObjectNode().put("id",saved.path("id").asText()).put("name",d.path("name").asText()).put("goal",p.path("goal").asText("")).put("source","native").put("kind",p.path("kind").asText(d.path("members").size()==1?"single":"multi")).put("templateKey",p.path("templateKey").asText(d.path("members").size()==1?"single":"supervisor")).put("memberCount",d.path("members").size()).put("currentDraftRevision",saved.path("revision").asLong()).putNull("latestVersion").putNull("publishedVersion").put("createdAt",saved.path("createdAt").asText()).put("updatedAt",saved.path("createdAt").asText()).put("status","pending_publish");if(p.has("icon"))summary.set("icon",p.get("icon"));return summary;}
 static JsonNode saved(Map<String,Object> row)throws Exception{var result=ConfigurationStore.JSON.createObjectNode().put("id",text(row,"agent_id")).put("revision",number(row,"revision")).put("createdAt",text(row,"created_at")).put("contentSha256",text(row,"content_sha256"));result.set("definition",ConfigurationStore.JSON.readTree(text(row,"definition_json")));return result;}
 JsonNode version(Accounts.Actor a,String version)throws Exception{
  LegacyDefinitions.uuid(version);var candidates=resources.db.read(c->rows(c,"SELECT r.* FROM studio_v2_agent_revision r JOIN studio_v2_agent a ON a.agent_id=r.agent_id AND a.tenant_id=r.tenant_id AND a.workspace_id=r.workspace_id WHERE a.tenant_id=? AND a.workspace_id=? AND a.created_by=? AND r.definition_json LIKE ?",a.tenantId(),a.spaceId(),a.userId(),"%"+version+"%"));for(var row:candidates){var saved=saved(row);if(versionId(saved).equals(version))return saved;}throw fail(404,"AGENT_VERSION_NOT_FOUND");
 }
 static String versionId(JsonNode saved){String value=saved.at("/definition/presentation/versionId").asText();if(value.isBlank())throw fail(409,"CONFIGURATION_REQUIRES_WORKBENCH_SAVE");return value;}
 static long revision(String value){try{long result=Long.parseLong(value);if(result<1)throw new NumberFormatException();return result;}catch(Exception e){throw fail(400,"EXPECTED_REVISION_REQUIRED");}}
}
