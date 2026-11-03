package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import java.time.Instant;
import java.util.*;

/** Consumer/session bindings only. Execution and events remain official Service authority. */
final class ExperienceChannelApi {
 static final String KIND="experience-session";
 final ExperienceConsumers consumers;final Resources resources;final ConfigurationStore configurations;final GrantedExperienceExecution execution;
 ExperienceChannelApi(ExperienceConsumers consumers,ConfigurationStore configurations,GrantedExperienceExecution execution){this.consumers=consumers;resources=consumers.resources;this.configurations=configurations;this.execution=execution;}
 static boolean owns(String path){return path.startsWith("/api/mobile/experience-channel/");}
 static GrantedExperienceExecution.Grant grant(ExperienceApplications.Snapshot snapshot){var p=snapshot.publication();return new GrantedExperienceExecution.Grant(snapshot.owner().principal(),p.path("applicationId").asText(),p.path("configurationRevision").asLong(),p.path("configurationSha256").asText(),p.path("releaseId").asText());}
 void runtime(){if(execution==null)throw fail(503,"AGENT_RUNTIME_UNAVAILABLE");}
 JsonNode binding(ExperienceConsumers.Consumer consumer,String session)throws Exception{
  LegacyDefinitions.uuid(session);return resources.db.read(c->{var row=one(c,"SELECT r.id,v.body_json,v.content_hash FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.kind=? AND r.deleted=FALSE AND JSON_VALUE(v.body_json,'$.experienceId')=? AND JSON_VALUE(v.body_json,'$.sessionId')=?",consumer.runtimePrincipal().tenantId(),consumer.runtimePrincipal().workspaceId(),consumer.id(),KIND,consumer.snapshot().experienceId(),session);if(row==null)throw fail(404,"EXPERIENCE_SESSION_NOT_FOUND");return checked(row,consumer);});
 }
 JsonNode checked(Map<String,Object> row,ExperienceConsumers.Consumer consumer)throws Exception{String encoded=text(row,"body_json");if(!Passwords.digest(encoded).equals(text(row,"content_hash")))throw fail(409,"EXPERIENCE_SESSION_HASH_MISMATCH");var body=(ObjectNode)ConfigurationStore.JSON.readTree(encoded);if(!body.path("consumerId").asText().equals(consumer.id())||!body.path("experienceId").asText().equals(consumer.snapshot().experienceId())||!body.path("identityKind").asText().equals(consumer.identityKind()))throw fail(404,"EXPERIENCE_SESSION_NOT_FOUND");body.put("bindingId",text(row,"id"));return body;}
 ExperienceApplications.Snapshot fixed(ExperienceConsumers.Consumer consumer,JsonNode binding){return new ExperienceApplications.Snapshot(consumer.snapshot().owner(),consumer.snapshot().experienceId(),consumer.snapshot().publicId(),binding.path("publication"));}
 JsonNode sessions(ExperienceConsumers.Consumer consumer)throws Exception{
  return resources.db.read(c->{var out=ConfigurationStore.JSON.createObjectNode();var items=out.putArray("items");for(var row:rows(c,"SELECT r.id,r.created_at,v.body_json,v.content_hash FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.kind=? AND r.deleted=FALSE AND JSON_VALUE(v.body_json,'$.experienceId')=? ORDER BY r.created_at DESC,r.id LIMIT 100",consumer.runtimePrincipal().tenantId(),consumer.runtimePrincipal().workspaceId(),consumer.id(),KIND,consumer.snapshot().experienceId())){var b=checked(row,consumer);if(b.hasNonNull("sessionId"))items.addObject().put("sessionId",b.path("sessionId").asText()).put("createdAt",Instant.ofEpochMilli(number(row,"created_at")).toString()).put("experienceVersion",b.at("/publication/version").asText());}return out;});
 }
 JsonNode send(ExperienceConsumers.Consumer consumer,JsonNode input,String key)throws Exception{
  runtime();fields(input,"input","sessionId");String text=required(input,"input",32768);AgentPublications.key(key);JsonNode bound;
  if(input.hasNonNull("sessionId"))bound=binding(consumer,LegacyDefinitions.uuid(input.path("sessionId").asText()));
  else {
   String id=ExperienceConsumers.identifier(KIND,Passwords.digest(consumer.runtimePrincipal()+":"+consumer.snapshot().experienceId()+":"+key));String digest=Passwords.digest(json(input));
   bound=resources.db.tx(c->{resources.writeContext(c,consumer.snapshot().owner());var row=one(c,"SELECT r.id,v.body_json,v.content_hash FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision WHERE r.id=? AND r.kind=? FOR UPDATE",id,KIND);if(row!=null){var existing=checked(row,consumer);if(!existing.path("firstRequestHash").asText().equals(digest))throw fail(409,"IDEMPOTENCY_CONFLICT");return existing;}
    var b=ConfigurationStore.JSON.createObjectNode().put("consumerId",consumer.id()).put("identityKind",consumer.identityKind()).put("experienceId",consumer.snapshot().experienceId()).put("firstRequestHash",digest).putNull("sessionId");b.set("publication",consumer.snapshot().publication().deepCopy());String encoded=json(b);long now=System.currentTimeMillis();update(c,"INSERT INTO studio_v2_resource VALUES (?,?,?,?,?,1,FALSE,?)",id,consumer.runtimePrincipal().tenantId(),consumer.runtimePrincipal().workspaceId(),consumer.id(),KIND,now);update(c,"INSERT INTO studio_v2_resource_version VALUES (?,?,1,?,?,?)",Jdbc.id(),id,encoded,Passwords.digest(encoded),now);b.put("bindingId",id);return b;
   });
  }
  var snapshot=fixed(consumer,bound);String session=bound.path("sessionId").asText("");
  if(session.isEmpty()){
   session=execution.createSession(grant(snapshot),consumer.runtimePrincipal(),ConfigurationStore.hash("experience-session:"+bound.path("bindingId").asText())).path("id").asText();LegacyDefinitions.uuid(session);
   String sid=session,bindingId=bound.path("bindingId").asText();resources.db.tx(c->{resources.writeContext(c,consumer.snapshot().owner());var row=one(c,"SELECT r.id,r.revision,v.body_json,v.content_hash FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision WHERE r.id=? AND r.kind=? FOR UPDATE",bindingId,KIND);if(row==null)throw fail(404,"EXPERIENCE_SESSION_NOT_FOUND");var current=(ObjectNode)checked(row,consumer);if(current.hasNonNull("sessionId")){if(!current.path("sessionId").asText().equals(sid))throw fail(409,"SESSION_BINDING_CONFLICT");return null;}current.remove("bindingId");current.put("sessionId",sid);String encoded=json(current);long revision=number(row,"revision")+1;update(c,"INSERT INTO studio_v2_resource_version VALUES (?,?,?,?,?,?)",Jdbc.id(),bindingId,revision,encoded,Passwords.digest(encoded),System.currentTimeMillis());update(c,"UPDATE studio_v2_resource SET revision=? WHERE id=?",revision,bindingId);return null;});
  }
  var result=(ObjectNode)execution.send(grant(snapshot),consumer.runtimePrincipal(),session,text,ConfigurationStore.hash("experience-turn:"+key));result.set("presentation",snapshot.publication().path("presentation"));return result;
 }
 JsonNode session(ExperienceConsumers.Consumer consumer,String id)throws Exception{runtime();var b=binding(consumer,id);var fixed=fixed(consumer,b);var out=ConfigurationStore.JSON.createObjectNode().put("sessionId",id);out.set("presentation",fixed.publication().path("presentation"));out.set("runs",node(execution.runs(grant(fixed),consumer.runtimePrincipal(),id)));return out;}
 JsonNode managementSession(ExperienceConsumers.Consumer consumer,String id)throws Exception{runtime();var b=binding(consumer,id);var fixed=fixed(consumer,b);var out=ConfigurationStore.JSON.createObjectNode().put("sessionId",id);out.set("presentation",fixed.publication().path("presentation"));out.set("runs",execution.managementRuns(grant(fixed),consumer.runtimePrincipal(),id));return out;}
 AccountApi.Result handle(HttpExchange x)throws Exception{
  String path=x.getRequestURI().getPath(),method=x.getRequestMethod();if(!owns(path))return null;x.getResponseHeaders().set("Cache-Control","no-store");String origin=x.getRequestHeaders().getFirst("Origin");if(!method.equals("GET")&&(!"1".equals(x.getRequestHeaders().getFirst("X-Studio-Request"))||origin==null))throw fail(403,"EXPERIENCE_ORIGIN_REQUIRED");
  var c=consumers.authenticate(x.getRequestHeaders().getFirst("Authorization"),origin);var query=AccountApi.query(x.getRequestURI().getRawQuery());String[] p=path.split("/");
  if(p.length==5){if(!query.isEmpty())throw fail(400,"INVALID_QUERY");if(p[4].equals("presentation")&&method.equals("GET"))return AccountApi.ok(c.snapshot().publication().path("presentation"));if(p[4].equals("sessions")&&method.equals("GET"))return AccountApi.ok(sessions(c));if(p[4].equals("runs")&&method.equals("POST"))return new AccountApi.Result(202,send(c,PlatformServer.body(x),x.getRequestHeaders().getFirst("Idempotency-Key")));}
  if(p.length>=6&&p[4].equals("sessions")){String sid=LegacyDefinitions.uuid(p[5]);if(p.length==6&&method.equals("GET")){if(!query.isEmpty())throw fail(400,"INVALID_QUERY");return AccountApi.ok(session(c,sid));}
   var b=binding(c,sid);var fixed=fixed(c,b);runtime();if(p.length==7){if(!Set.of("runId","after").containsAll(query.keySet()))throw fail(400,"INVALID_QUERY");String run=query.get("runId");if(run!=null)LegacyDefinitions.uuid(run);
    if(p[6].equals("events")&&method.equals("GET"))return AccountApi.ok(execution.publicEvents(grant(fixed),c.runtimePrincipal(),sid,query.getOrDefault("after","0"),run));
    if(run==null)throw fail(400,"RUN_ID_REQUIRED");
    if(p[6].equals("cancel")&&method.equals("POST")){fields(PlatformServer.body(x));return AccountApi.ok(execution.cancel(grant(fixed),c.runtimePrincipal(),sid,run));}
    if(p[6].equals("cards")&&method.equals("GET")){var cards=new ExperienceCardsApi(resources,configurations,(a,s,r)->execution.run(grant(fixed),c.runtimePrincipal(),s,r));return AccountApi.ok(cards.resolve(fixed.owner(),sid,run));}
   }
  }
  throw fail(404,"EXPERIENCE_CHANNEL_ROUTE_NOT_FOUND");
 }
 AccountApi.Result management(HttpExchange x,Accounts.Actor actor)throws Exception{
  String path=x.getRequestURI().getPath();if(!path.matches("/api/studio/experiences/[^/]+/preview/sessions(/[^/]+(/evidence)?)?"))return null;if(!x.getRequestMethod().equals("GET"))throw fail(405,"METHOD_NOT_ALLOWED");if(x.getRequestURI().getRawQuery()!=null)throw fail(400,"INVALID_QUERY");String[] p=path.split("/");String id=LegacyDefinitions.uuid(p[4]);consumers.experiences.owned(actor,id);var snapshot=new ExperienceApplications.Snapshot(actor,id,id,ConfigurationStore.JSON.createObjectNode());var consumer=new ExperienceConsumers.Consumer(ExperienceConsumers.previewConsumerId(actor,id),"preview",snapshot,"",Long.MAX_VALUE,actor.sessionHash(),"");
  if(p.length==7)return AccountApi.ok(sessions(consumer));String sid=LegacyDefinitions.uuid(p[7]);if(p.length==8)return AccountApi.ok(managementSession(consumer,sid));var bound=binding(consumer,sid);runtime();return AccountApi.ok(execution.evidence(grant(fixed(consumer,bound)),consumer.runtimePrincipal(),sid));
 }
}
